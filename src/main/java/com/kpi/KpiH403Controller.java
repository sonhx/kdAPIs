package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Types;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiH403Controller - REST Controller for KPI H4.03
 * "Mức độ hài lòng SV về hoạt động ngoại khóa" (Thang điểm 1.00–5.00, chu kỳ Học kỳ).
 *
 * Supports both:
 * - Automated S-Link survey recalculation & breakdown (/recalculate, /breakdown)
 * - Minimal manual & Excel input (/template, /save, /upload, /data) with per-period auto-lock
 */
@RestController
@RequestMapping({"/api/kpi/h403", "/kpi/h403", "/api/kpi/calculate/h403", "/kpi/calculate/h403"})
public class KpiH403Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiH403Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_h403_hai_long_sv_hoat_dong_ngoai_khoa.xlsx";
    private static final BigDecimal MIN_SCORE = BigDecimal.ONE;
    private static final BigDecimal MAX_SCORE = new BigDecimal("5.00");
    private static final double DEFAULT_TARGET = 3.5;

    private static final Pattern SCHOOL_YEAR_PATTERN = Pattern.compile("(20\\d{2}|19\\d{2})\\s*[-–_/]\\s*(20\\d{2}|19\\d{2})");

    @Autowired
    private KpiH403CalculationService calculationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    private static class TermPeriodInfo {
        final String term;
        final String schoolYear;
        final String periodCode;
        final String label;

        TermPeriodInfo(String term, String schoolYear) {
            this.term = term;
            this.schoolYear = schoolYear;
            this.periodCode = "TERM_" + schoolYear + "_" + term;
            this.label = term + " " + schoolYear;
        }
    }

    private static class ManualSatisfactionRow {
        String periodCode;
        String term;
        String schoolYear;
        String reportPeriodLabel;
        int rowOrder;
        BigDecimal averageScore;
        String sourceMode;
        String fileName;
        String batchId;
    }

    // -------------------------------------------------------------------------
    // Existing Automated S-Link Survey Endpoints
    // -------------------------------------------------------------------------

    /**
     * Triggers recalculation of KPI H4.03 from S-Link surveys.
     * Supports both POST and GET for seamless UI integration.
     */
    @RequestMapping(value = {"", "/recalculate", "/calculate"}, method = {RequestMethod.GET, RequestMethod.POST}, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> recalculate(
            @RequestParam(value = "forceAll", defaultValue = "true") boolean forceAll,
            @RequestParam(value = "periodCode", required = false) String periodCode,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "periodId", required = false) Integer periodId,
            @RequestParam(value = "overwriteLocked", defaultValue = "false") boolean overwriteLocked) {
        String rawPeriod = (periodCode != null && !periodCode.trim().isEmpty())
                ? periodCode.trim()
                : (period != null && !period.trim().isEmpty() ? period.trim() : null);
        String normalizedPeriodCode = null;
        if (rawPeriod != null) {
            TermPeriodInfo parsed = parseTermPeriod(rawPeriod);
            normalizedPeriodCode = parsed != null ? parsed.periodCode : rawPeriod;
        }
        log.info("Received recalculation request for KPI H4.03 (forceAll={}, periodCode={}, periodId={}, overwriteLocked={})",
                forceAll, normalizedPeriodCode, periodId, overwriteLocked);
        try {
            JSONObject result = (normalizedPeriodCode != null || periodId != null || overwriteLocked)
                    ? calculationService.calculateAndSaveH403(null, forceAll, normalizedPeriodCode, periodId, overwriteLocked)
                    : calculationService.calculateAndSaveH403(null, forceAll);
            return jsonOk(result);
        } catch (Exception e) {
            log.error("Error triggering H4.03 recalculation: ", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return jsonServerError(err);
        }
    }

    /**
     * Retrieves breakdown of sub-criteria ratings for KPI H4.03.
     */
    @GetMapping(value = "/breakdown", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getBreakdown(@RequestParam(value = "periodCode", required = false) String periodCode) {
        try {
            JSONObject result = calculationService.getBreakdown(periodCode);
            return jsonOk(result);
        } catch (Exception e) {
            log.error("Error getting H4.03 breakdown: ", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return jsonServerError(err);
        }
    }

    // -------------------------------------------------------------------------
    // Minimal Manual & Excel Input Endpoints (Term, School Year, Average Score)
    // -------------------------------------------------------------------------

    /**
     * 1. GET /kpi/h403/template
     * Downloads the minimal Excel template for H4.03.
     */
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    return buildXlsxDownloadResponse(data);
                }
            }
            byte[] fallback = buildFallbackWorkbook();
            return buildXlsxDownloadResponse(fallback);
        } catch (Exception e) {
            log.error("Error downloading H4.03 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 2. POST /kpi/h403/save
     * Saves a single manual entry: { term, school_year, average_score, period, uploaded_by }.
     */
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String periodParam = body != null && body.get("period") != null ? String.valueOf(body.get("period")).trim() : null;
            String rawTerm = body != null && body.get("term") != null ? String.valueOf(body.get("term")).trim() : null;
            String rawSchoolYear = body != null && body.get("school_year") != null ? String.valueOf(body.get("school_year")).trim() : null;
            Object rawScoreObj = body != null ? body.get("average_score") : null;
            Integer uploadedBy = parseIntegerObj(body != null ? body.get("uploaded_by") : null);
            boolean isBackfill = body != null && (Boolean.TRUE.equals(body.get("is_backfill"))
                    || "true".equalsIgnoreCase(String.valueOf(body.get("is_backfill"))));
            String departmentId = body != null && body.get("department_id") != null
                    ? String.valueOf(body.get("department_id")).trim()
                    : null;

            TermPeriodInfo fallbackFromPeriod = parseTermPeriod(periodParam);
            String term = (rawTerm != null && !rawTerm.isEmpty())
                    ? normalizeSemester(rawTerm)
                    : (fallbackFromPeriod != null ? fallbackFromPeriod.term : null);
            String schoolYear = (rawSchoolYear != null && !rawSchoolYear.isEmpty())
                    ? normalizeSchoolYear(rawSchoolYear)
                    : (fallbackFromPeriod != null ? fallbackFromPeriod.schoolYear : null);

            if (term == null) {
                result.put("status", "ERROR");
                result.put("message", "Học kỳ không hợp lệ. Vui lòng chọn HK1, HK2 hoặc HK3.");
                return jsonBadRequest(result);
            }
            if (schoolYear == null) {
                result.put("status", "ERROR");
                result.put("message", "Năm học không hợp lệ. Vui lòng nhập theo định dạng YYYY-YYYY (ví dụ: 2025-2026).");
                return jsonBadRequest(result);
            }

            BigDecimal score = parseDecimalObject(rawScoreObj);
            if (score == null) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng nhập Điểm trung bình hợp lệ (thang 1.00 – 5.00).");
                return jsonBadRequest(result);
            }
            score = score.setScale(2, RoundingMode.HALF_UP);
            if (score.compareTo(MIN_SCORE) < 0 || score.compareTo(MAX_SCORE) > 0) {
                result.put("status", "ERROR");
                result.put("message", "Điểm trung bình (" + score + ") phải nằm trong khoảng từ 1.00 đến 5.00.");
                return jsonBadRequest(result);
            }

            TermPeriodInfo periodInfo = new TermPeriodInfo(term, schoolYear);

            // Policy 1A: ensure submitted Term + School Year matches selected KPI card period (unless in Hồi tố/backfill mode)
            if (!isBackfill) {
                String cycleError = KpiPeriodValidationHelper.validateSingleCycle(periodParam, List.of(periodInfo.periodCode));
                if (cycleError != null) {
                    result.put("status", "ERROR");
                    result.put("message", cycleError);
                    return jsonBadRequest(result);
                }
            }

            ManualSatisfactionRow rec = new ManualSatisfactionRow();
            rec.periodCode = periodInfo.periodCode;
            rec.term = periodInfo.term;
            rec.schoolYear = periodInfo.schoolYear;
            rec.reportPeriodLabel = periodInfo.label;
            rec.rowOrder = 1;
            rec.averageScore = score;
            rec.sourceMode = "MANUAL_DIRECT";
            rec.fileName = null;
            rec.batchId = UUID.randomUUID().toString();

            persistManualRow(rec, uploadedBy, departmentId);

            JSONObject dataRes = buildDataResponse(rec.periodCode, true);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", String.format("Đã lưu số liệu KPI H4.03 cho %s (%.2f / 5.00 Điểm).", rec.reportPeriodLabel, rec.averageScore.doubleValue()));
            return jsonOk(dataRes);
        } catch (Exception e) {
            log.error("Error saving manual H4.03 entry", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi lưu dữ liệu H4.03: " + e.getMessage());
            return jsonServerError(result);
        }
    }

    /**
     * 3. POST /kpi/h403/upload
     * Uploads a minimal Excel file (Học kỳ, Năm học, Điểm trung bình 1–5).
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "sample_size", required = false) Integer sampleSize,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings,
            @RequestParam(value = "is_backfill", required = false, defaultValue = "false") boolean isBackfill,
            @RequestParam(value = "department_id", required = false) String departmentId) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return jsonBadRequest(result);
            }

            String originalFilename = file.getOriginalFilename() != null
                    ? file.getOriginalFilename()
                    : TEMPLATE_FILENAME;
            String lowerName = originalFilename.toLowerCase(Locale.ROOT);
            if (!lowerName.endsWith(".xlsx") && !lowerName.endsWith(".xls")) {
                result.put("status", "ERROR");
                result.put("message", "Chỉ hỗ trợ định dạng tệp Excel (.xlsx hoặc .xls).");
                return jsonBadRequest(result);
            }

            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();
            Map<String, ManualSatisfactionRow> parsedByPeriod = new LinkedHashMap<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ trong tệp Excel.");
                    return jsonBadRequest(result);
                }

                int headerRowIdx = -1;
                int colTerm = -1;
                int colSchoolYear = -1;
                int colCombinedPeriod = -1;
                int colScore = -1;

                int maxScan = Math.min(dataSheet.getLastRowNum(), 12);
                for (int r = 0; r <= maxScan; r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;

                    int tCol = -1, yCol = -1, pCol = -1, sCol = -1;
                    for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                        String h = normalizeText(getCellString(row.getCell(c), evaluator));
                        if (h.isEmpty()) continue;

                        if (tCol < 0 && (h.contains("hoc ky") || h.contains("hoc ki") || h.equals("term") || h.equals("semester") || h.equals("ky") || h.equals("ky (*)"))) {
                            tCol = c;
                        } else if (yCol < 0 && (h.contains("nam hoc") || h.equals("school year") || h.equals("nam") || h.equals("nam (*)"))) {
                            yCol = c;
                        } else if (pCol < 0 && (h.contains("ky bao cao") || h.contains("nam / ky") || h.contains("nam/ky") || h.equals("period"))) {
                            pCol = c;
                        } else if (sCol < 0 && (h.contains("diem trung binh") || h.contains("diem") || h.contains("average") || h.contains("score") || h.contains("h4.02") || h.contains("h403") || h.contains("hai long"))) {
                            sCol = c;
                        }
                    }

                    boolean hasPeriodCols = (tCol >= 0 && yCol >= 0) || pCol >= 0;
                    if (hasPeriodCols && sCol >= 0) {
                        headerRowIdx = r;
                        colTerm = tCol;
                        colSchoolYear = yCol;
                        colCombinedPeriod = pCol;
                        colScore = sCol;
                        break;
                    }
                }

                if (headerRowIdx < 0 || colScore < 0) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy cột \"Học kỳ (*)\", \"Năm học (*)\" và \"Điểm trung bình (1–5) (*)\" trong tệp Excel. Vui lòng dùng đúng tệp mẫu H4.03.");
                    return jsonBadRequest(result);
                }

                int rowOrder = 0;
                for (int r = headerRowIdx + 1; r <= dataSheet.getLastRowNum(); r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;

                    String firstCol = normalizeText(getCellString(row.getCell(0), evaluator));
                    if (firstCol.startsWith("ghi chu") || firstCol.startsWith("luu y")
                            || firstCol.startsWith("huong dan") || firstCol.startsWith("tong")) {
                        break;
                    }

                    String rawTerm = colTerm >= 0 ? getCellString(row.getCell(colTerm), evaluator) : "";
                    String rawYear = colSchoolYear >= 0 ? getCellString(row.getCell(colSchoolYear), evaluator) : "";
                    String rawCombined = colCombinedPeriod >= 0 ? getCellString(row.getCell(colCombinedPeriod), evaluator) : "";
                    Cell scoreCell = row.getCell(colScore);
                    String rawScoreText = getCellString(scoreCell, evaluator);

                    // Skip completely blank trailing rows or pre-filled rows without score
                    if (rawTerm.isEmpty() && rawYear.isEmpty() && rawCombined.isEmpty() && rawScoreText.isEmpty()) {
                        continue;
                    }
                    if (rawScoreText.isEmpty()) {
                        continue;
                    }

                    String term;
                    String schoolYear;
                    if (colTerm >= 0 && colSchoolYear >= 0) {
                        if (rawTerm.isEmpty()) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Thiếu thông tin Học kỳ.");
                            return jsonBadRequest(result);
                        }
                        term = normalizeSemester(rawTerm);
                        if (term == null) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Học kỳ \"" + rawTerm + "\" không hợp lệ (chỉ chấp nhận HK1, HK2 hoặc HK3).");
                            return jsonBadRequest(result);
                        }
                        if (rawYear.isEmpty()) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Thiếu thông tin Năm học.");
                            return jsonBadRequest(result);
                        }
                        schoolYear = normalizeSchoolYear(rawYear);
                        if (schoolYear == null) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Năm học \"" + rawYear + "\" không hợp lệ (định dạng chuẩn YYYY-YYYY, ví dụ 2025-2026).");
                            return jsonBadRequest(result);
                        }
                    } else {
                        TermPeriodInfo parsed = parseTermPeriod(rawCombined);
                        if (parsed == null) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Kỳ báo cáo \"" + rawCombined + "\" phải gồm Học kỳ (HK1/HK2/HK3) và Năm học (YYYY-YYYY).");
                            return jsonBadRequest(result);
                        }
                        term = parsed.term;
                        schoolYear = parsed.schoolYear;
                    }

                    BigDecimal score = parseDecimal(scoreCell, evaluator);
                    if (score == null) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Điểm trung bình \"" + rawScoreText + "\" không phải là số hợp lệ.");
                        return jsonBadRequest(result);
                    }
                    score = score.setScale(2, RoundingMode.HALF_UP);
                    if (score.compareTo(MIN_SCORE) < 0 || score.compareTo(MAX_SCORE) > 0) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Điểm trung bình (" + score + ") phải nằm trong khoảng từ 1.00 đến 5.00.");
                        return jsonBadRequest(result);
                    }

                    TermPeriodInfo pi = new TermPeriodInfo(term, schoolYear);
                    rowOrder++;
                    ManualSatisfactionRow rec = new ManualSatisfactionRow();
                    rec.periodCode = pi.periodCode;
                    rec.term = pi.term;
                    rec.schoolYear = pi.schoolYear;
                    rec.reportPeriodLabel = pi.label;
                    rec.rowOrder = rowOrder;
                    rec.averageScore = score;
                    rec.sourceMode = "EXCEL_UPLOAD";
                    rec.fileName = originalFilename;
                    rec.batchId = batchId;

                    parsedByPeriod.put(pi.periodCode, rec);
                }
            }

            if (parsedByPeriod.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel chưa có giá trị Điểm trung bình (1–5). Vui lòng nhập điểm vào ô màu vàng rồi tải lên lại.");
                return jsonBadRequest(result);
            }

            // Enforce Policy 1A: strict single-cycle validation against selected KPI card period (or within file for Hồi tố/backfill)
            String cycleError = KpiPeriodValidationHelper.validateSingleCycle(isBackfill ? null : period, parsedByPeriod.keySet());
            if (cycleError != null) {
                result.put("status", "ERROR");
                result.put("message", cycleError);
                return jsonBadRequest(result);
            }

            String activePeriod = null;
            if (batchLedgerService != null && parsedByPeriod.size() == 1) {
                ManualSatisfactionRow rec = parsedByPeriod.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "H4.03";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.reportPeriodLabel;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.SCORE;
                incoming.scoreValue = rec.averageScore.doubleValue();
                incoming.sampleSize = (sampleSize != null && sampleSize > 0) ? sampleSize : null;
                incoming.computedValue = rec.averageScore.doubleValue();
                incoming.rowCount = 1;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId != null ? sourceOrgId : departmentId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "Điểm", () -> ensureLegacySeededH403(rec.periodCode),
                    committed -> recomputeH403FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy, departmentId),
                    () -> buildDataResponse(rec.periodCode, true));
            }
            for (ManualSatisfactionRow rec : parsedByPeriod.values()) {
                persistManualRow(rec, uploadedBy, departmentId);
                activePeriod = rec.periodCode;
            }

            JSONObject dataRes = buildDataResponse(activePeriod, true);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", "Đã tải lên và lưu dữ liệu KPI H4.03 thành công.");
            return jsonOk(dataRes);
        } catch (Exception e) {
            log.error("Error parsing/uploading H4.03 Excel file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi đọc tệp Excel H4.03: " + e.getMessage());
            return jsonServerError(result);
        }
    }

    /**
     * 4. GET /kpi/h403/data
     * Returns saved manual satisfaction summary rows & active period record.
     */
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false, defaultValue = "true") boolean exactPeriod) {
        try {
            TermPeriodInfo parsed = parseTermPeriod(period);
            String targetPeriod = parsed != null
                    ? parsed.periodCode
                    : (period != null && !period.trim().isEmpty() ? period.trim() : null);

            JSONObject dataRes = buildDataResponse(targetPeriod, exactPeriod && targetPeriod != null);
            dataRes.put("status", "SUCCESS");
            return jsonOk(dataRes);
        } catch (Exception e) {
            log.error("Error retrieving H4.03 manual data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể tải dữ liệu H4.03: " + e.getMessage());
            return jsonServerError(err);
        }
    }

    /**
     * 5. DELETE /kpi/h403/data
     * Deletes saved manual satisfaction record for a given period, unlocks S-Link auto-sync, and invalidates cache.
     */
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(@RequestParam("period") String period) {
        JSONObject res = new JSONObject();
        try {
            if (period == null || period.trim().isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Vui lòng cung cấp kỳ báo cáo cần xóa.");
                return jsonBadRequest(res);
            }

            TermPeriodInfo parsed = parseTermPeriod(period);
            String targetPeriod = parsed != null ? parsed.periodCode : period.trim();
            String label = parsed != null ? parsed.label : KpiPeriodValidationHelper.formatDisplayLabel(targetPeriod);

            int deleted = deleteExistingPeriodRows(targetPeriod);
            unlockKpiDataPoint(targetPeriod, parsed);
            invalidateKpiCache();

            JSONObject dataRes = buildDataResponse(targetPeriod, true);
            dataRes.put("status", "SUCCESS");
            dataRes.put("deleted_count", deleted);
            dataRes.put("message", "Đã xóa dữ liệu nhập thủ công KPI H4.03 cho " + label + ".");
            return jsonOk(dataRes);
        } catch (Exception e) {
            log.error("Error deleting H4.03 manual data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu H4.03: " + e.getMessage());
            return jsonServerError(res);
        }
    }

    // -------------------------------------------------------------------------
    // Normalization & Parsing Helpers (package-private for unit testing)
    // -------------------------------------------------------------------------

    String normalizeSemester(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String clean = normalizeText(raw);
        if (clean.isEmpty()) return null;

        // Check summer / HK3 first
        if (clean.equals("he") || clean.contains("ky he") || clean.contains("ki he") || clean.contains("summer")) {
            return "HK3";
        }
        // Explicit HK token first (handles period codes such as TERM_2025-2026_HK1)
        Matcher hkMatcher = Pattern.compile("(?:^|[^a-z])hk[_\\s-]*([123])(?:[^0-9]|$)").matcher(clean);
        if (hkMatcher.find()) {
            return "HK" + hkMatcher.group(1);
        }
        // Match HK1/HK2/HK3, Hoc ky 1/2/3, Ky 1/2/3, Semester 1/2/3, or Roman I/II/III
        Matcher numMatcher = Pattern.compile("(?:^|\\b)(?:hk|hoc\\s*k[yi]|k[yi]|semester|term)[_\\s-]*(\\d+)(?:\\b|_|$)").matcher(clean);
        if (numMatcher.find()) {
            String n = numMatcher.group(1);
            if ("1".equals(n) || "2".equals(n) || "3".equals(n)) {
                return "HK" + n;
            }
            return null;
        }
        Matcher romanMatcher = Pattern.compile("(?:^|\\b)(?:hk|hoc\\s*k[yi]|k[yi]|semester|term)[_\\s-]*(iii|ii|i)(?:\\b|_|$)").matcher(clean);
        if (romanMatcher.find()) {
            String rom = romanMatcher.group(1);
            if ("i".equals(rom)) return "HK1";
            if ("ii".equals(rom)) return "HK2";
            if ("iii".equals(rom)) return "HK3";
        }
        if ("1".equals(clean) || "2".equals(clean) || "3".equals(clean)) {
            return "HK" + clean;
        }
        return null;
    }

    String normalizeSchoolYear(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        Matcher m = SCHOOL_YEAR_PATTERN.matcher(raw.trim());
        if (!m.find()) return null;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        if (y2 != y1 + 1) return null;
        return y1 + "-" + y2;
    }

    private TermPeriodInfo parseTermPeriod(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String sy = normalizeSchoolYear(raw);
        String hk = normalizeSemester(raw);
        if (sy != null && hk != null) {
            return new TermPeriodInfo(hk, sy);
        }
        return null;
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    // -------------------------------------------------------------------------
    // Persistence & Response Helpers
    // -------------------------------------------------------------------------

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchH403(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        TermPeriodInfo parsed = parseTermPeriod(period);
        String p = parsed != null ? parsed.periodCode : period.trim();
        return batchLedgerService.executeDeleteSingleBatch("H4.03", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.SCORE,
            batchId, actorId, actorName, () -> ensureLegacySeededH403(p),
            outcome -> recomputeH403FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId, null), () -> buildDataResponse(p, true));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchH403(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String rawP = body != null && body.get("period") != null ? String.valueOf(body.get("period")) : "";
        TermPeriodInfo parsed = parseTermPeriod(rawP);
        String p = parsed != null ? parsed.periodCode : rawP.trim();
        return batchLedgerService.executeRenameBatch("H4.03", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p, true));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchH403(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String rawP = body != null && body.get("period") != null ? String.valueOf(body.get("period")) : "";
        TermPeriodInfo parsed = parseTermPeriod(rawP);
        String p = parsed != null ? parsed.periodCode : rawP.trim();
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("H4.03", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.SCORE,
            body, outcome -> recomputeH403FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId, null), () -> buildDataResponse(p, true));
    }

    private void ensureLegacySeededH403(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, average_score, source_mode, file_name, uploaded_by, batch_id " +
                "FROM dbo.kpi_h403_manual_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            double score = r.get("average_score") instanceof Number ? ((Number) r.get("average_score")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("H4.03", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_H403_" + periodCode),
                KpiShortFormController.ShortShape.SCORE, score, null, score, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                null, r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededH403 notice: {}", e.getMessage()); }
    }

    private void recomputeH403FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId, String departmentId) {
        TermPeriodInfo parsed = parseTermPeriod(periodCode);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            deleteExistingPeriodRows(periodCode);
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        ManualSatisfactionRow rec = new ManualSatisfactionRow();
        rec.periodCode = periodCode;
        rec.term = parsed != null ? parsed.term : "HK1";
        rec.schoolYear = parsed != null ? parsed.schoolYear : "2025-2026";
        rec.reportPeriodLabel = parsed != null ? parsed.label : periodCode;
        rec.rowOrder = 1;
        rec.averageScore = BigDecimal.valueOf(agg.computedValue).setScale(2, RoundingMode.HALF_UP);
        rec.sourceMode = latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD";
        rec.fileName = activeBatches.size() == 1 ? latest.fileName : (activeBatches.size() + " đợt khảo sát (TB gia quyền)");
        rec.batchId = latest.batchId;
        persistManualRow(rec, actorId, departmentId);
    }

    private void persistManualRow(ManualSatisfactionRow rec, Integer uploadedBy, String departmentId) {
        deleteExistingPeriodRows(rec.periodCode);

        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_h403_manual_summary " +
            "(period_code, term, school_year, report_period_label, row_order, average_score, source_mode, " +
            "validation_status, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
            ps -> {
                ps.setString(1, rec.periodCode);
                ps.setString(2, rec.term);
                ps.setString(3, rec.schoolYear);
                ps.setString(4, rec.reportPeriodLabel);
                ps.setInt(5, rec.rowOrder);
                ps.setBigDecimal(6, rec.averageScore);
                ps.setString(7, rec.sourceMode);
                if (rec.fileName == null || rec.fileName.trim().isEmpty()) {
                    ps.setNull(8, Types.NVARCHAR);
                } else {
                    ps.setString(8, rec.fileName.trim());
                }
                if (uploadedBy != null) {
                    ps.setInt(9, uploadedBy);
                } else {
                    ps.setNull(9, Types.INTEGER);
                }
                ps.setString(10, rec.batchId);
            }
        );

        String syncNote = buildCalcNote(rec.reportPeriodLabel, rec.averageScore.doubleValue(), rec.sourceMode, rec.fileName);
        syncToKpiDataPoints(rec.periodCode, rec.term, rec.schoolYear, rec.averageScore, syncNote, rec.sourceMode, departmentId);
        invalidateKpiCache();
    }

    private void invalidateKpiCache() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ex) {
                log.warn("Notice invalidating KPI cache after H4.03 update: {}", ex.getMessage());
            }
        }
    }

    private int deleteExistingPeriodRows(String periodCode) {
        String targetKey = KpiPeriodValidationHelper.canonicalKey(periodCode);
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT id, period_code FROM dbo.kpi_h403_manual_summary"
        );
        int deleted = 0;
        for (Map<String, Object> row : existing) {
            String rowCode = Objects.toString(row.get("period_code"), "");
            if (rowCode.equalsIgnoreCase(periodCode)
                    || (!targetKey.isEmpty() && targetKey.equals(KpiPeriodValidationHelper.canonicalKey(rowCode)))) {
                deleted += jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_h403_manual_summary WHERE id = ?",
                    row.get("id")
                );
            }
        }
        return deleted;
    }

    private String buildCalcNote(String label, double score, String sourceMode, String fileName) {
        if ("EXCEL_UPLOAD".equalsIgnoreCase(sourceMode)) {
            String f = (fileName != null && !fileName.isEmpty()) ? fileName : TEMPLATE_FILENAME;
            return String.format(
                "[Từ tệp \"%s\"]: %s — Điểm trung bình hài lòng SV về hoạt động ngoại khóa (H4.03) = %.2f / 5.00.",
                f, label, score
            );
        }
        return String.format(
            "[Nhập thủ công H4.03]: %s — Điểm trung bình hài lòng SV về hoạt động ngoại khóa = %.2f / 5.00.",
            label, score
        );
    }

    private JSONObject buildDataResponse(String targetPeriod, boolean exactOnly) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "H4.03");
        res.put("active_period", targetPeriod != null ? targetPeriod : JSONObject.NULL);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, term, school_year, report_period_label, row_order, average_score, " +
            "source_mode, validation_status, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_h403_manual_summary ORDER BY school_year DESC, term DESC, id DESC"
        );

        String targetKey = targetPeriod != null ? KpiPeriodValidationHelper.canonicalKey(targetPeriod) : "";
        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String term = Objects.toString(row.get("term"), "");
            String sy = Objects.toString(row.get("school_year"), "");
            String label = Objects.toString(row.get("report_period_label"), (term + " " + sy).trim());
            double score = row.get("average_score") != null
                    ? ((Number) row.get("average_score")).doubleValue()
                    : 0.0;
            String sourceMode = Objects.toString(row.get("source_mode"), "MANUAL_DIRECT");
            String fileName = Objects.toString(row.get("file_name"), "");

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("term", term);
            jo.put("school_year", sy);
            jo.put("report_period_label", label);
            jo.put("row_order", row.get("row_order"));
            jo.put("average_score", score);
            jo.put("source_mode", sourceMode);
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("file_name", fileName);
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (latestRow == null) {
                latestRow = jo;
            }
            if (activeRow == null && !targetKey.isEmpty()) {
                if (pCode.equalsIgnoreCase(targetPeriod)
                        || targetKey.equals(KpiPeriodValidationHelper.canonicalKey(pCode))
                        || targetKey.equals(KpiPeriodValidationHelper.canonicalKey(label))) {
                    activeRow = jo;
                }
            }
        }

        JSONObject selected = activeRow != null ? activeRow : (exactOnly ? null : latestRow);
        res.put("rows", rowsArr);

        if (selected != null) {
            double avgVal = selected.getDouble("average_score");
            String label = selected.getString("report_period_label");
            String sourceMode = selected.optString("source_mode", "MANUAL_DIRECT");
            String fileName = selected.optString("file_name", "");

            res.put("active_period", selected.getString("period_code"));
            res.put("active_row", selected);
            res.put("active_report_label", label);
            res.put("active_value", avgVal);
            res.put("file_name", fileName);
            res.put("uploaded_at", selected.optString("uploaded_at", ""));
            res.put("batch_id", selected.optString("batch_id", ""));
            res.put("calc_note", buildCalcNote(label, avgVal, sourceMode, fileName));
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_report_label", targetPeriod != null ? KpiPeriodValidationHelper.formatDisplayLabel(targetPeriod) : "");
            res.put("active_value", JSONObject.NULL);
        }

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isBlank()) {
            ensureLegacySeededH403(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "H4.03", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        return res;
    }

    private void syncToKpiDataPoints(String periodCode, String term, String schoolYear,
                                     BigDecimal actualValue, String notes, String entrySource, String explicitDeptId) {
        try {
            Integer kpiId = null;
            double targetVal = DEFAULT_TARGET;
            try {
                List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 kpi_id, target FROM dbo.kpi_definitions WHERE kpi_code = 'H4.03' AND (is_deleted = 0 OR is_deleted IS NULL)"
                );
                if (!kpiRows.isEmpty()) {
                    kpiId = ((Number) kpiRows.get(0).get("kpi_id")).intValue();
                    if (kpiRows.get(0).get("target") != null) {
                        targetVal = ((Number) kpiRows.get(0).get("target")).doubleValue();
                    }
                }
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition H4.03 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = resolvePeriodId(periodCode, term, schoolYear);
            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for H4.03.", periodCode);
                return;
            }

            int statusId = actualValue.doubleValue() >= targetVal ? 5 : 4;

            // 1. Institutional record (department_id IS NULL)
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );
            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = ?, updated_by_system = 'KpiH403Controller', is_auto_locked = 1, locked_at = GETDATE() WHERE data_id = ?",
                    actualValue, statusId, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked, locked_at) VALUES (?, ?, ?, GETDATE(), ?, ?, ?, 'KpiH403Controller', 1, GETDATE())",
                    kpiId, periodId, actualValue, statusId, notes, entrySource
                );
            }

            // 2. Assigned & explicit department records (respecting manual lock)
            try {
                Set<String> targetDeptIds = new LinkedHashSet<>();
                List<String> assignedDeptIds = jdbcTemplate.queryForList(
                    "SELECT DISTINCT department_id FROM dbo.kpi_assignments WHERE kpi_id = ? AND department_id IS NOT NULL",
                    String.class, kpiId
                );
                if (assignedDeptIds != null) {
                    for (String d : assignedDeptIds) {
                        if (d != null && !d.trim().isEmpty() && !"null".equalsIgnoreCase(d.trim())) {
                            targetDeptIds.add(d.trim());
                        }
                    }
                }
                if (explicitDeptId != null && !explicitDeptId.trim().isEmpty() && !"null".equalsIgnoreCase(explicitDeptId.trim())) {
                    targetDeptIds.add(explicitDeptId.trim());
                }
                for (String deptId : targetDeptIds) {
                    List<Map<String, Object>> deptRows = jdbcTemplate.queryForList(
                        "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id = ? ORDER BY data_id DESC",
                        kpiId, periodId, deptId
                    );
                    if (!deptRows.isEmpty()) {
                        int dataId = ((Number) deptRows.get(0).get("data_id")).intValue();
                        jdbcTemplate.update(
                            "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = ?, updated_by_system = 'KpiH403Controller', is_auto_locked = 1, locked_at = GETDATE() WHERE data_id = ?",
                            actualValue, statusId, notes, entrySource, dataId
                        );
                    } else {
                        jdbcTemplate.update(
                            "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, department_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked, locked_at) VALUES (?, ?, ?, ?, GETDATE(), ?, ?, ?, 'KpiH403Controller', 1, GETDATE())",
                            kpiId, periodId, deptId, actualValue, statusId, notes, entrySource
                        );
                    }
                }
            } catch (Exception exDept) {
                log.warn("Notice syncing department records for H4.03: {}", exDept.getMessage());
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI H4.03 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private void unlockKpiDataPoint(String periodCode, TermPeriodInfo parsed) {
        try {
            Integer kpiId = null;
            List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'H4.03' AND (is_deleted = 0 OR is_deleted IS NULL)"
            );
            if (!kpiRows.isEmpty() && kpiRows.get(0).get("kpi_id") != null) {
                kpiId = ((Number) kpiRows.get(0).get("kpi_id")).intValue();
            }
            if (kpiId == null) return;

            Integer periodId = resolvePeriodId(
                periodCode,
                parsed != null ? parsed.term : null,
                parsed != null ? parsed.schoolYear : null
            );
            if (periodId == null) return;

            jdbcTemplate.update(
                "UPDATE dbo.kpi_data_points SET is_auto_locked = 0, updated_at = GETDATE() " +
                "WHERE kpi_id = ? AND period_id = ? AND updated_by_system = 'KpiH403Controller'",
                kpiId, periodId
            );
        } catch (Exception e) {
            log.warn("Notice unlocking kpi_data_points for H4.03 ({}): {}", periodCode, e.getMessage());
        }
    }

    private Integer resolvePeriodId(String periodCode, String term, String schoolYear) {
        Integer found = null;
        try {
            if (term != null && schoolYear != null) {
                found = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR (cycle_id = 6 AND period_code LIKE ? AND period_code LIKE ?)",
                    Integer.class, periodCode, "%" + schoolYear + "%", "%" + term + "%"
                );
            } else {
                found = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ?",
                    Integer.class, periodCode
                );
            }
        } catch (Exception ignore) {
            found = null;
        }
        if (found != null && found > 0) {
            return found;
        }
        if (kpiExtendService != null) {
            try {
                int createdId = kpiExtendService.resolveOrCreatePeriodInstanceByCode(6, "term", periodCode);
                if (createdId > 0) {
                    return createdId;
                }
            } catch (Exception ex) {
                log.warn("Notice creating historical period_instance for H4.03 ({}): {}", periodCode, ex.getMessage());
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Workbook & HTTP Helpers
    // -------------------------------------------------------------------------

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        ));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("H4.03 - Hai long SV NK");
            sheet.setColumnWidth(0, 3000);
            sheet.setColumnWidth(1, 5000);
            sheet.setColumnWidth(2, 6000);
            sheet.setColumnWidth(3, 9000);

            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0)
                 .setCellValue("Biểu mẫu nhập liệu KPI H4.03 — MỨC ĐỘ HÀI LÒNG SV VỀ HOẠT ĐỘNG NGOẠI KHÓA");

            Row header = sheet.createRow(3);
            header.createCell(0).setCellValue("STT");
            header.createCell(1).setCellValue("Học kỳ (*)");
            header.createCell(2).setCellValue("Năm học (*)");
            header.createCell(3).setCellValue("Điểm trung bình (1–5) (*)");

            Row sample = sheet.createRow(4);
            sample.createCell(0).setCellValue(1);
            sample.createCell(1).setCellValue("HK1");
            sample.createCell(2).setCellValue("2025-2026");

            XSSFSheet guide = wb.createSheet("Huongdan");
            guide.setColumnWidth(0, 24000);
            guide.createRow(0).createCell(0)
                 .setCellValue("HƯỚNG DẪN NHẬP LIỆU KPI H4.03 — MỨC ĐỘ HÀI LÒNG SV VỀ HOẠT ĐỘNG NGOẠI KHÓA");
            guide.createRow(1).createCell(0)
                 .setCellValue("1. Chọn Học kỳ (HK1, HK2 hoặc HK3) và Năm học (YYYY-YYYY) khớp với kỳ đang chọn trên thẻ KPI.");
            guide.createRow(2).createCell(0)
                 .setCellValue("2. Nhập Điểm trung bình khảo sát theo thang 1.00 – 5.00 (ví dụ: 4.10).");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private Sheet findDataSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (!name.contains("huong") && !name.contains("guide")) {
                return s;
            }
        }
        return workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null) return "";
                switch (cv.getCellType()) {
                    case STRING:
                        return cv.getStringValue().trim();
                    case NUMERIC:
                        double d = cv.getNumberValue();
                        if (d == Math.floor(d) && !Double.isInfinite(d)) {
                            return String.valueOf((long) d);
                        }
                        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
                    case BOOLEAN:
                        return String.valueOf(cv.getBooleanValue());
                    default:
                        return "";
                }
            }
            if (type == CellType.STRING) {
                return cell.getStringCellValue().trim();
            }
            if (type == CellType.NUMERIC) {
                double d = cell.getNumericCellValue();
                if (d == Math.floor(d) && !Double.isInfinite(d)) {
                    return String.valueOf((long) d);
                }
                return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            }
            if (type == CellType.BOOLEAN) {
                return String.valueOf(cell.getBooleanCellValue());
            }
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    private BigDecimal parseDecimal(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC) {
                return BigDecimal.valueOf(cell.getNumericCellValue());
            }
            if (cell.getCellType() == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv != null && cv.getCellType() == CellType.NUMERIC) {
                    return BigDecimal.valueOf(cv.getNumberValue());
                }
            }
            String s = getCellString(cell, evaluator).replace(",", ".").replaceAll("[^0-9.\\-]", "");
            if (s.isEmpty()) return null;
            return new BigDecimal(s);
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal parseDecimalObject(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) {
            return BigDecimal.valueOf(((Number) raw).doubleValue());
        }
        String s = String.valueOf(raw).trim().replace(",", ".");
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer parseIntegerObj(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) return ((Number) raw).intValue();
        try {
            String s = String.valueOf(raw).trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private ResponseEntity<String> jsonOk(JSONObject body) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    private ResponseEntity<String> jsonBadRequest(JSONObject body) {
        return ResponseEntity.badRequest()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    private ResponseEntity<String> jsonServerError(JSONObject body) {
        return ResponseEntity.status(500)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }
}
