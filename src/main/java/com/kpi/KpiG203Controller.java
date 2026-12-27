package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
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
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiG203Controller - Dedicated REST endpoints for KPI G2.03 (TT KT&ĐBCLGD)
 * - G2.03: "Tỷ lệ GV được tập huấn QA/ OBE" = GV tham dự tập huấn / tổng GV × 100%
 * Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 */
@RestController
@RequestMapping({"/api/kpi/g203", "/kpi/g203"})
public class KpiG203Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiG203Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_g203_tap_huan_qa_obe_gv.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_g203_qa_obe_training is managed via migration V58.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(raw.trim());
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            return period.trim().toUpperCase();
        }
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
        }
        return "SCHOOLYEAR_2025-2026";
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/g203/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    return buildXlsxDownloadResponse(data);
                }
            }
            byte[] dynamicData = buildFallbackWorkbook();
            return buildXlsxDownloadResponse(dynamicData);
        } catch (Exception e) {
            log.error("Error downloading G2.03 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[] years = {"2022-2023", "2023-2024", "2024-2025", "2025-2026", "2026-2027"};
            XSSFSheet sheet = wb.createSheet("G2.03 - Tap huan QA OBE");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("KE KHAI KPI G2.03 - TY LE GV DUOC TAP HUAN QA/ OBE");
            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT", "Nam hoc", "So GV tham du tap huan QA/ OBE",
                "Tong so GV"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 0; i < years.length; i++) {
                int rIdx = 4 + i;
                Row r = sheet.createRow(rIdx);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(years[i]);
            }

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 22000);
            String[] lines = {
                "HUONG DAN SU DUNG BIEU MAU KPI G2.03 (TT KT&DBCLGD - CHU KY NAM HOC)",
                "1. Nhap So GV tham du tap huan QA/ OBE va Tong so GV theo tung nam hoc.",
                "2. Tai len file Excel de he thong tu dong tinh ty le % va dong bo KPI G2.03."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/g203/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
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
            @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();

            Map<String, TrainingRecord> parsedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI G2.03.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                parseSheet(dataSheet, evaluator, parsedMap, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedMap.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI G2.03.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && parsedMap.size() == 1) {
                TrainingRecord rec = parsedMap.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "G2.03";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.schoolYear;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) rec.trainedLecturers;
                incoming.denominator = (double) rec.totalLecturers;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rec.trainedRate;
                incoming.rowCount = 1;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.notes = rec.notes;
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%",
                    () -> ensureLegacySeededG203(rec.periodCode),
                    committed -> recomputeG203FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode)
                );
            }

            String lastPeriodCode = null;
            for (TrainingRecord rec : parsedMap.values()) {
                rec.fileName = originalFilename;
                rec.batchId = batchId;
                upsertRecord(rec, "EXCEL_UPLOAD", uploadedBy);
                syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", originalFilename);
                lastPeriodCode = rec.periodCode;
            }

            invalidateKpiCache();

            String targetPeriod = normalizePeriod(period, lastPeriodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI G2.03 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing G2.03 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase();
            if (name.contains("huong dan") || name.contains("hướng dẫn") || name.contains("huongdan")) {
                continue;
            }
            if (name.contains("g2.03") || name.contains("g203") || name.contains("tap huan") || name.contains("tập huấn") || name.contains("obe")) {
                return wb.getSheetAt(i);
            }
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase();
            if (!name.contains("huong dan") && !name.contains("hướng dẫn") && !name.contains("huongdan")) {
                return wb.getSheetAt(i);
            }
        }
        return null;
    }

    private void parseSheet(Sheet sheet, FormulaEvaluator evaluator,
                            Map<String, TrainingRecord> parsedMap, List<String> errors) {
        int headerRowIdx = -1;
        int colStt = 0, colYear = 1, colTrained = 2, colTotal = 3, colNotes = -1;

        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundYearCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String text = getCellString(row.getCell(c), evaluator).toLowerCase();
                if (text.isEmpty() || text.length() > 60) continue;
                if (text.contains("năm học") || text.contains("nam hoc")) {
                    foundYearCol = c;
                } else if (text.contains("tổng") || text.contains("tong") || text.contains("tập huấn") || text.contains("tap huan")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("năm học") || h.contains("nam hoc")) colYear = c;
                    else if (h.contains("tổng") || h.contains("tong")) colTotal = c;
                    else if (h.contains("tập huấn") || h.contains("tap huan") || h.contains("tham dự") || h.contains("tham du") || h.contains("obe") || h.contains("qa")) colTrained = c;
                    else if (h.contains("ghi chú") || h.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        int order = 0;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String yearRaw = getCellString(row.getCell(colYear), evaluator);
            String sy = normalizeSchoolYear(yearRaw);
            if (sy == null) continue;

            Integer trained = parseNonNegativeInt(row.getCell(colTrained), evaluator);
            Integer total = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if (trained == null && total == null) {
                continue;
            }

            String label = "Năm học " + sy;
            if (total == null || total <= 0) {
                errors.add(label + ": Tổng số GV phải lớn hơn 0.");
                continue;
            }
            if (trained == null || trained < 0 || trained > total) {
                errors.add(label + ": Số GV tham dự tập huấn QA/ OBE không hợp lệ (0 ≤ Số GV tập huấn ≤ Tổng số GV).");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);
            String periodCode = "SCHOOLYEAR_" + sy;

            TrainingRecord rec = new TrainingRecord();
            rec.rowOrder = stt != null && stt > 0 ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = sy;
            rec.totalLecturers = total;
            rec.trainedLecturers = trained;
            rec.trainedRate = Math.round(((double) trained / total) * 10000.0) / 100.0;
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/g203/save (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping("/save")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String periodCode = normalizePeriod(payload.optString("period", ""), null);
            String sy = normalizeSchoolYear(periodCode);
            String schoolYear = sy != null ? sy : "2025-2026";

            Integer totalLecturers = payload.has("total_lecturers") && !payload.isNull("total_lecturers") && !payload.optString("total_lecturers").isBlank()
                    ? payload.optInt("total_lecturers", -1) : null;
            Integer trainedLecturers = payload.has("trained_lecturers") && !payload.isNull("trained_lecturers") && !payload.optString("trained_lecturers").isBlank()
                    ? payload.optInt("trained_lecturers", -1) : null;

            if (totalLecturers == null || totalLecturers <= 0 || trainedLecturers == null || trainedLecturers < 0 || trainedLecturers > totalLecturers) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu G2.03 không hợp lệ: Tổng số GV > 0 và 0 ≤ Số GV tập huấn QA/ OBE ≤ Tổng số GV.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            TrainingRecord rec = new TrainingRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.totalLecturers = totalLecturers;
            rec.trainedLecturers = trainedLecturers;
            rec.trainedRate = Math.round(((double) trainedLecturers / totalLecturers) * 10000.0) / 100.0;
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI G2.03 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual G2.03 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu G2.03: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/g203/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching G2.03 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu G2.03: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/g203/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches(
                    "G2.03", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    () -> ensureLegacySeededG203(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod)
                );
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ?", normalizedPeriod);
            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting G2.03 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu G2.03: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchG203(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("G2.03", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededG203(p),
            outcome -> recomputeG203FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchG203(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("G2.03", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchG203(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("G2.03", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeG203FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    private void ensureLegacySeededG203(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, total_lecturers, trained_lecturers, trained_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int trained = r.get("trained_lecturers") instanceof Number ? ((Number) r.get("trained_lecturers")).intValue() : 0;
            int tot = r.get("total_lecturers") instanceof Number ? ((Number) r.get("total_lecturers")).intValue() : 0;
            double rate = r.get("trained_rate") instanceof Number ? ((Number) r.get("trained_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("G2.03", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_G203_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) trained, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededG203 notice: {}", e.getMessage()); }
    }

    private void recomputeG203FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        TrainingRecord rec = new TrainingRecord();
        rec.periodCode = periodCode;
        rec.schoolYear = sy != null ? sy : "2025-2026";
        rec.rowOrder = 1;
        rec.trainedLecturers = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        rec.totalLecturers = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        rec.trainedRate = agg.computedValue;
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %,d / %,d GV tập huấn QA/OBE (%.2f%%).", activeBatches.size(), rec.trainedLecturers, rec.totalLecturers, rec.trainedRate)
            : (latest.notes != null ? latest.notes : "");
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(TrainingRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_g203_qa_obe_training WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g203_qa_obe_training SET " +
                "school_year = ?, row_order = ?, total_lecturers = ?, trained_lecturers = ?, trained_rate = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    setNullableInt(ps, 3, rec.totalLecturers);
                    setNullableInt(ps, 4, rec.trainedLecturers);
                    setNullableDecimal(ps, 5, rec.trainedRate);
                    ps.setString(6, sourceMode);
                    ps.setString(7, rec.notes != null ? rec.notes : "");
                    ps.setString(8, rec.fileName);
                    setNullableInt(ps, 9, uploadedBy);
                    ps.setString(10, rec.batchId);
                    ps.setLong(11, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g203_qa_obe_training " +
                "(period_code, school_year, row_order, total_lecturers, trained_lecturers, trained_rate, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.totalLecturers);
                    setNullableInt(ps, 5, rec.trainedLecturers);
                    setNullableDecimal(ps, 6, rec.trainedRate);
                    ps.setString(7, sourceMode);
                    ps.setString(8, rec.notes != null ? rec.notes : "");
                    ps.setString(9, rec.fileName);
                    setNullableInt(ps, 10, uploadedBy);
                    ps.setString(11, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(TrainingRecord rec, String entrySource, String fileName) {
        if (rec.trainedRate == null || rec.totalLecturers == null || rec.trainedLecturers == null) return;
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        String note = String.format(
            "%sNăm học %s có %,d / %,d GV tham dự tập huấn QA/ OBE → Tỷ lệ G2.03: %.2f%%.",
            prefix, rec.schoolYear, rec.trainedLecturers, rec.totalLecturers, rec.trainedRate
        );
        syncToKpiDataPoints(rec.periodCode, rec.schoolYear, rec.trainedRate, note, entrySource);
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'G2.03' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition G2.03 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = 7 AND (period_code = ? OR period_code = ?)",
                    Integer.class, periodCode, schoolYear
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for G2.03.", periodCode, schoolYear);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiG203Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiG203Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI G2.03 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "G2.03");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, total_lecturers, trained_lecturers, trained_rate, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_g203_qa_obe_training ORDER BY school_year ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", Objects.toString(row.get("school_year"), ""));
            jo.put("row_order", row.get("row_order"));

            putNullableInt(jo, "total_lecturers", row.get("total_lecturers"));
            putNullableInt(jo, "trained_lecturers", row.get("trained_lecturers"));
            putNullableDouble(jo, "trained_rate", row.get("trained_rate"));

            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod)) {
                activeRow = jo;
            }
            latestRow = jo;
            latestFileName = jo.optString("file_name", null);
            latestUploadedAt = jo.optString("uploaded_at", null);
            latestBatchId = jo.optString("batch_id", null);
        }

        JSONObject selected = activeRow != null ? activeRow : latestRow;
        res.put("rows", rowsArr);
        if (selected != null) {
            Object rate = selected.opt("trained_rate");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_rate", rate != null ? rate : JSONObject.NULL);

            if (rate != null && rate != JSONObject.NULL) {
                String fileSrc = selected.optString("file_name", "Excel");
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: Năm học %s có %,d / %,d GV tham dự tập huấn QA/ OBE → Tỷ lệ G2.03: %.2f%%.",
                    fileSrc, selected.getString("school_year"),
                    selected.optInt("trained_lecturers", 0), selected.optInt("total_lecturers", 0),
                    selected.optDouble("trained_rate", 0.0)
                ));
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededG203(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "G2.03", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        return res;
    }

    private void invalidateKpiCache() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }
    }

    private void setNullableInt(java.sql.PreparedStatement ps, int idx, Integer val) throws java.sql.SQLException {
        if (val != null) ps.setInt(idx, val);
        else ps.setNull(idx, Types.INTEGER);
    }

    private void setNullableDecimal(java.sql.PreparedStatement ps, int idx, Double val) throws java.sql.SQLException {
        if (val != null) ps.setBigDecimal(idx, BigDecimal.valueOf(val));
        else ps.setNull(idx, Types.DECIMAL);
    }

    private void putNullableInt(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).intValue());
        else jo.put(key, JSONObject.NULL);
    }

    private void putNullableDouble(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).doubleValue());
        else jo.put(key, JSONObject.NULL);
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return "";
            return switch (cv.getCellType()) {
                case STRING -> cv.getStringValue().trim();
                case NUMERIC -> {
                    double d = cv.getNumberValue();
                    yield (d == Math.floor(d)) ? String.valueOf((long) d) : String.valueOf(d);
                }
                case BOOLEAN -> String.valueOf(cv.getBooleanValue());
                default -> "";
            };
        } catch (Exception e) {
            return cell.toString().trim();
        }
    }

    private Integer parseNonNegativeInt(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double d = cv.getNumberValue();
                return d < 0 ? null : (int) Math.round(d);
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().replaceAll("[,\\s]", "").trim();
                if (s.isEmpty()) return null;
                int v = Integer.parseInt(s);
                return v >= 0 ? v : null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static class TrainingRecord {
        int rowOrder;
        String periodCode;
        String schoolYear;
        Integer totalLecturers;
        Integer trainedLecturers;
        Double trainedRate;
        String notes;
        String fileName;
        String batchId;
    }
}
