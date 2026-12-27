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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiG201Controller - Dedicated REST endpoints for KPI G2.01
 * - G2.01: "Tỷ lệ GV có trình độ tiến sĩ" = Số GV tiến sĩ / tổng GV cơ hữu × 100%
 * Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 */
@RestController
@RequestMapping({"/api/kpi/g201", "/kpi/g201"})
public class KpiG201Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiG201Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_g201_gv_trinh_do_tien_si.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_g201_phd_lecturers_summary is managed via migration V74.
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

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/g201/template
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
            log.error("Error downloading G2.01 template", e);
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

            XSSFSheet sheet = wb.createSheet("G2.01 - GV Tien si");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("KE KHAI KPI G2.01 - TY LE GV CO TRINH DO TIEN SI");
            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT", "Nam hoc", "So GV co trinh do tien si",
                "Tong GV co huu"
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

            XSSFSheet info = wb.createSheet("Huong dan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                "HUONG DAN SU DUNG BIEU MAU KPI G2.01 (CHU KY NAM HOC)",
                "1. Nhap day du So GV co trinh do tien si va Tong GV co huu (> 0) theo tung nam hoc.",
                "2. Tai len file Excel de he thong tu dong tinh ty le % va dong bo KPI G2.01."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/g201/upload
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

            Map<String, SummaryRecord> parsedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI G2.01.");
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
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI G2.01.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && parsedMap.size() == 1) {
                SummaryRecord rec = parsedMap.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "G2.01";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.schoolYear;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) rec.phdLecturers;
                incoming.denominator = (double) rec.totalFulltimeLecturers;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rec.phdRate;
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
                    () -> ensureLegacySeededG201(rec.periodCode),
                    committed -> recomputeG201FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode)
                );
            }

            String lastPeriodCode = null;
            for (SummaryRecord rec : parsedMap.values()) {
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
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI G2.01 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing G2.01 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("g2.01") || norm.contains("g201") || norm.contains("tien si")
                    || norm.contains("phd") || norm.contains("tong hop")) {
                return wb.getSheetAt(i);
            }
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (!norm.contains("huong dan") && !norm.contains("huongdan")) {
                return wb.getSheetAt(i);
            }
        }
        return null;
    }

    private void parseSheet(Sheet sheet, FormulaEvaluator evaluator,
                            Map<String, SummaryRecord> parsedMap, List<String> errors) {
        int headerRowIdx = -1;
        int colStt = 0, colYear = 1, colPhd = 2, colTotal = 3, colNotes = -1;

        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundYearCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String text = normalizeText(getCellString(row.getCell(c), evaluator));
                if (text.isEmpty() || text.length() > 80) continue;
                if (text.contains("nam hoc")) {
                    foundYearCol = c;
                } else if (text.contains("tien si") || text.contains("co huu") || text.contains("tong") || text.contains("giang vien")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam hoc")) colYear = c;
                    else if ((h.contains("tong") || h.contains("co huu")) && !h.contains("ty le") && !h.contains("%")) colTotal = c;
                    else if ((h.contains("tien si") || h.contains("phd")) && !h.contains("ty le") && !h.contains("%")) colPhd = c;
                    else if (h.contains("ghi chu")) colNotes = c;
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

            Integer phdLecturers = parseNonNegativeInt(row.getCell(colPhd), evaluator);
            Integer excelTotalFulltime = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if (phdLecturers == null && excelTotalFulltime == null) {
                continue;
            }

            String periodCode = "SCHOOLYEAR_" + sy;
            Integer resolvedTotal = excelTotalFulltime;

            String label = "Năm học " + sy;
            if (resolvedTotal == null || resolvedTotal <= 0) {
                errors.add(label + ": Vui lòng nhập Tổng GV cơ hữu hợp lệ (> 0) vào cột Tổng GV cơ hữu.");
                continue;
            }
            if (phdLecturers == null || phdLecturers < 0 || phdLecturers > resolvedTotal) {
                errors.add(label + ": Số GV có trình độ tiến sĩ không hợp lệ (0 ≤ Số GV tiến sĩ ≤ Tổng GV cơ hữu [" + resolvedTotal + "]).");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);

            SummaryRecord rec = new SummaryRecord();
            rec.rowOrder = (stt != null && stt > 0) ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = sy;
            rec.phdLecturers = phdLecturers;
            rec.totalFulltimeLecturers = resolvedTotal;
            rec.phdRate = Math.round(((double) phdLecturers / resolvedTotal) * 10000.0) / 100.0;
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/g201/save (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping("/save")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String periodCode = normalizePeriod(payload.optString("period", ""), null);
            String sy = normalizeSchoolYear(periodCode);
            String schoolYear = sy != null ? sy : "2025-2026";

            Integer totalFulltimeLecturers = payload.has("total_fulltime_lecturers") && !payload.isNull("total_fulltime_lecturers") && !payload.optString("total_fulltime_lecturers").isBlank()
                    ? payload.optInt("total_fulltime_lecturers", -1) : null;
            Integer phdLecturers = payload.has("phd_lecturers") && !payload.isNull("phd_lecturers") && !payload.optString("phd_lecturers").isBlank()
                    ? payload.optInt("phd_lecturers", -1) : null;

            if (totalFulltimeLecturers == null || totalFulltimeLecturers <= 0 || phdLecturers == null || phdLecturers < 0 || phdLecturers > totalFulltimeLecturers) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu G2.01 không hợp lệ: Tổng GV cơ hữu > 0 và 0 ≤ Số GV tiến sĩ ≤ Tổng GV cơ hữu.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            SummaryRecord rec = new SummaryRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.phdLecturers = phdLecturers;
            rec.totalFulltimeLecturers = totalFulltimeLecturers;
            rec.phdRate = Math.round(((double) phdLecturers / totalFulltimeLecturers) * 10000.0) / 100.0;
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI G2.01 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual G2.01 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu G2.01: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/g201/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching G2.01 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu G2.01: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/g201/data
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
                    "G2.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    () -> ensureLegacySeededG201(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_g201_phd_lecturers_summary WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod)
                );
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_g201_phd_lecturers_summary WHERE period_code = ?", normalizedPeriod);
            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting G2.01 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu G2.01: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchG201(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("G2.01", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededG201(p),
            outcome -> recomputeG201FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchG201(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("G2.01", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchG201(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("G2.01", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeG201FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    private void ensureLegacySeededG201(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, phd_lecturers, total_fulltime_lecturers, phd_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_g201_phd_lecturers_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int phd = r.get("phd_lecturers") instanceof Number ? ((Number) r.get("phd_lecturers")).intValue() : 0;
            int tot = r.get("total_fulltime_lecturers") instanceof Number ? ((Number) r.get("total_fulltime_lecturers")).intValue() : 0;
            double rate = r.get("phd_rate") instanceof Number ? ((Number) r.get("phd_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("G2.01", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_G201_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) phd, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededG201 notice: {}", e.getMessage()); }
    }

    private void recomputeG201FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_g201_phd_lecturers_summary WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        SummaryRecord rec = new SummaryRecord();
        rec.periodCode = periodCode;
        rec.schoolYear = sy != null ? sy : "2025-2026";
        rec.rowOrder = 1;
        rec.phdLecturers = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        rec.totalFulltimeLecturers = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        rec.phdRate = agg.computedValue;
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %,d / %,d GV tiến sĩ (%.2f%%).", activeBatches.size(), rec.phdLecturers, rec.totalFulltimeLecturers, rec.phdRate)
            : (latest.notes != null ? latest.notes : "");
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_g201_phd_lecturers_summary WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g201_phd_lecturers_summary SET " +
                "school_year = ?, row_order = ?, phd_lecturers = ?, total_fulltime_lecturers = ?, phd_rate = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    setNullableInt(ps, 3, rec.phdLecturers);
                    setNullableInt(ps, 4, rec.totalFulltimeLecturers);
                    setNullableDecimal(ps, 5, rec.phdRate);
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
                "INSERT INTO dbo.kpi_g201_phd_lecturers_summary " +
                "(period_code, school_year, row_order, phd_lecturers, total_fulltime_lecturers, phd_rate, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.phdLecturers);
                    setNullableInt(ps, 5, rec.totalFulltimeLecturers);
                    setNullableDecimal(ps, 6, rec.phdRate);
                    ps.setString(7, sourceMode);
                    ps.setString(8, rec.notes != null ? rec.notes : "");
                    ps.setString(9, rec.fileName);
                    setNullableInt(ps, 10, uploadedBy);
                    ps.setString(11, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(SummaryRecord rec, String entrySource, String fileName) {
        if (rec.phdRate == null || rec.totalFulltimeLecturers == null || rec.phdLecturers == null) return;
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        String note = String.format(
            "%sNăm học %s có %,d / %,d GV cơ hữu có trình độ tiến sĩ → Tỷ lệ G2.01: %.2f%%.",
            prefix, rec.schoolYear, rec.phdLecturers, rec.totalFulltimeLecturers, rec.phdRate
        );
        syncToKpiDataPoints(rec.periodCode, rec.schoolYear, rec.phdRate, note, entrySource);
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'G2.01' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition G2.01 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for G2.01.", periodCode, schoolYear);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiG201Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiG201Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI G2.01 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "G2.01");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, phd_lecturers, total_fulltime_lecturers, phd_rate, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_g201_phd_lecturers_summary ORDER BY school_year ASC"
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

            putNullableInt(jo, "phd_lecturers", row.get("phd_lecturers"));
            putNullableInt(jo, "total_fulltime_lecturers", row.get("total_fulltime_lecturers"));
            putNullableDouble(jo, "phd_rate", row.get("phd_rate"));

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
            Object rate = selected.opt("phd_rate");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_rate", rate != null ? rate : JSONObject.NULL);

            if (rate != null && rate != JSONObject.NULL) {
                String fileSrc = selected.optString("file_name", "Excel");
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: Năm học %s có %,d / %,d GV cơ hữu có trình độ tiến sĩ → Tỷ lệ G2.01: %.2f%%.",
                    fileSrc, selected.getString("school_year"),
                    selected.optInt("phd_lecturers", 0), selected.optInt("total_fulltime_lecturers", 0),
                    selected.optDouble("phd_rate", 0.0)
                ));
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededG201(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "G2.01", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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

    private void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val != null) ps.setInt(idx, val);
        else ps.setNull(idx, Types.INTEGER);
    }

    private void setNullableDecimal(PreparedStatement ps, int idx, Double val) throws SQLException {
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

    private static class SummaryRecord {
        int rowOrder;
        String periodCode;
        String schoolYear;
        Integer phdLecturers;
        Integer totalFulltimeLecturers;
        Double phdRate;
        String notes;
        String fileName;
        String batchId;
    }
}
