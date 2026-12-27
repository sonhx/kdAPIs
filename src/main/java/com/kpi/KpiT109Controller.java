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
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT109Controller - Dedicated REST endpoints for KPI T1.09 (P. QLKHCN & HTQT)
 * - T1.09: "Tỷ lệ SV tham gia NCKH" = SV có đề tài hoặc công trình / tổng SV × 100%
 * Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 */
@RestController
@RequestMapping({"/api/kpi/t109", "/kpi/t109"})
public class KpiT109Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT109Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t109_sv_tham_gia_nckh.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_t109_student_research_summary is managed via migration V71.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(raw.trim());
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private String resolveTemplateSchoolYear(String period) {
        String sy = normalizeSchoolYear(period);
        if (sy != null) {
            return sy;
        }
        LocalDate now = LocalDate.now();
        int y = now.getYear();
        return now.getMonthValue() >= 9 ? (y + "-" + (y + 1)) : ((y - 1) + "-" + y);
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
        return "SCHOOLYEAR_" + resolveTemplateSchoolYear(null);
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
    // 1. GET /kpi/t109/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(@RequestParam(value = "period", required = false) String period) {
        try {
            String targetSchoolYear = resolveTemplateSchoolYear(period);
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    byte[] adapted = adaptTemplateBytesToSingleSchoolYear(data, targetSchoolYear);
                    return buildXlsxDownloadResponse(adapted);
                }
            }
            byte[] dynamicData = buildFallbackWorkbook(targetSchoolYear);
            return buildXlsxDownloadResponse(dynamicData);
        } catch (Exception e) {
            log.error("Error downloading T1.09 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] adaptTemplateBytesToSingleSchoolYear(byte[] rawBytes, String targetSchoolYear) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(rawBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
            Sheet dataSheet = findDataSheet(wb);
            if (dataSheet != null) {
                int headerRowIdx = -1;
                int colStt = -1;
                int colYear = 0;
                for (int r = 0; r <= Math.min(12, dataSheet.getLastRowNum()); r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;
                    int foundYearCol = -1;
                    int foundMetricCol = -1;
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String text = normalizeText(getCellString(row.getCell(c), evaluator));
                        if (text.isEmpty() || text.length() > 80) continue;
                        if (text.contains("nam hoc")) {
                            foundYearCol = c;
                        } else if (text.contains("de tai") || text.contains("cong trinh") || text.contains("nckh") || text.contains("tong")) {
                            foundMetricCol = c;
                        }
                    }
                    if (foundYearCol >= 0 && foundMetricCol >= 0) {
                        headerRowIdx = r;
                        for (int c = 0; c < row.getLastCellNum(); c++) {
                            String h = normalizeText(getCellString(row.getCell(c), evaluator));
                            if (h.equals("stt")) colStt = c;
                            else if (h.contains("nam hoc")) colYear = c;
                        }
                        break;
                    }
                }
                if (headerRowIdx < 0) headerRowIdx = 3;

                int dataRowIdx = headerRowIdx + 1;
                Row dataRow = dataSheet.getRow(dataRowIdx);
                if (dataRow == null) dataRow = dataSheet.createRow(dataRowIdx);

                if (colStt >= 0 && colStt != colYear) {
                    Cell sttCell = dataRow.getCell(colStt);
                    if (sttCell == null) sttCell = dataRow.createCell(colStt);
                    KpiTemplateProfileHelper.setCellNumericSafely(sttCell, 1);
                }

                Cell yearCell = dataRow.getCell(colYear);
                if (yearCell == null) yearCell = dataRow.createCell(colYear);
                KpiTemplateProfileHelper.setCellStringSafely(yearCell, targetSchoolYear);

                for (int i = dataSheet.getNumMergedRegions() - 1; i >= 0; i--) {
                    CellRangeAddress region = dataSheet.getMergedRegion(i);
                    if (region != null && region.getFirstRow() > dataRowIdx) {
                        dataSheet.removeMergedRegion(i);
                    }
                }

                for (int r = dataSheet.getLastRowNum(); r > dataRowIdx; r--) {
                    Row extra = dataSheet.getRow(r);
                    if (extra != null) {
                        dataSheet.removeRow(extra);
                    }
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildFallbackWorkbook(String targetSchoolYear) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("T1.09 - SV tham gia NCKH");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HOC VIEN CONG NGHE BUU CHINH VIEN THONG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0).setCellValue("Bieu mau nhap lieu KPI T1.09 - TY LE SV THAM GIA NCKH");
            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT", "Năm học", "Số SV có đề tài hoặc công trình NCKH",
                "Tổng số SV"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            Row r = sheet.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue(targetSchoolYear);

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                "HUONG DAN SU DUNG BIEU MAU KPI T1.09 (P. QLKHCN & HTQT - CHU KY NAM HOC)",
                "1. Moi tep Excel chi khai bao dung 1 nam hoc khop voi the KPI dang chon.",
                "2. Nhap day du So SV co de tai hoac cong trinh NCKH (>= 0) va Tong so SV (> 0) cho nam hoc do.",
                "3. Tai len file Excel de he thong tu dong tinh ty le % va dong bo KPI T1.09."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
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
        return ResponseEntity.internalServerError()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(body.toString());
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t109/upload
    // -------------------------------------------------------------------------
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
            @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return jsonBadRequest(result);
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
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI T1.09.");
                    return jsonBadRequest(result);
                }
                parseSheet(dataSheet, evaluator, parsedMap, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return jsonBadRequest(result);
            }

            if (parsedMap.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI T1.09.");
                return jsonBadRequest(result);
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return jsonBadRequest(result);
            }

            if (batchLedgerService != null && parsedMap.size() == 1) {
                SummaryRecord rec = parsedMap.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "T1.09";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.schoolYear;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) rec.researchStudents;
                incoming.denominator = (double) rec.totalStudents;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rec.researchRate;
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
                    () -> ensureLegacySeededT109(rec.periodCode),
                    committed -> recomputeT109FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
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
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.09 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return jsonOk(responsePayload);
        } catch (Exception e) {
            log.error("Error processing T1.09 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return jsonBadRequest(result);
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("t1.09") || norm.contains("t109") || norm.contains("nckh")
                    || norm.contains("nghien cuu") || norm.contains("de tai") || norm.contains("tong hop")) {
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
        int colStt = 0, colYear = 1, colResearch = 2, colTotal = 3, colNotes = -1;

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
                } else if (text.contains("de tai") || text.contains("cong trinh") || text.contains("nckh") || text.contains("tong")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam hoc")) colYear = c;
                    else if (h.contains("tong") && !h.contains("ty le") && !h.contains("%")) colTotal = c;
                    else if ((h.contains("de tai") || h.contains("cong trinh") || h.contains("nckh") || h.contains("nghien cuu")) && !h.contains("ty le") && !h.contains("%")) colResearch = c;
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

            Integer researchStudents = parseNonNegativeInt(row.getCell(colResearch), evaluator);
            Integer excelTotalStudents = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if (researchStudents == null && excelTotalStudents == null) {
                continue;
            }

            String periodCode = "SCHOOLYEAR_" + sy;
            Integer resolvedTotal = excelTotalStudents;

            String label = "Năm học " + sy;
            if (resolvedTotal == null || resolvedTotal <= 0) {
                errors.add(label + ": Vui lòng nhập Tổng số SV hợp lệ (> 0) vào cột Tổng số SV.");
                continue;
            }
            if (researchStudents == null || researchStudents < 0 || researchStudents > resolvedTotal) {
                errors.add(label + ": Số SV có đề tài hoặc công trình NCKH không hợp lệ (0 ≤ Số SV NCKH ≤ Tổng số SV [" + resolvedTotal + "]).");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);

            SummaryRecord rec = new SummaryRecord();
            rec.rowOrder = (stt != null && stt > 0) ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = sy;
            rec.researchStudents = researchStudents;
            rec.totalStudents = resolvedTotal;
            rec.researchRate = Math.round(((double) researchStudents / resolvedTotal) * 10000.0) / 100.0;
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/t109/save (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String periodCode = normalizePeriod(payload.optString("period", ""), null);
            String sy = normalizeSchoolYear(periodCode);
            String schoolYear = sy != null ? sy : resolveTemplateSchoolYear(null);

            Integer totalStudents = payload.has("total_students") && !payload.isNull("total_students") && !payload.optString("total_students").isBlank()
                    ? payload.optInt("total_students", -1) : null;
            Integer researchStudents = payload.has("research_students") && !payload.isNull("research_students") && !payload.optString("research_students").isBlank()
                    ? payload.optInt("research_students", -1) : null;

            if (totalStudents == null || totalStudents <= 0 || researchStudents == null || researchStudents < 0 || researchStudents > totalStudents) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu T1.09 không hợp lệ: Tổng số SV > 0 và 0 ≤ Số SV có đề tài hoặc công trình NCKH ≤ Tổng số SV.");
                return jsonBadRequest(res);
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            SummaryRecord rec = new SummaryRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.researchStudents = researchStudents;
            rec.totalStudents = totalStudents;
            rec.researchRate = Math.round(((double) researchStudents / totalStudents) * 10000.0) / 100.0;
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI T1.09 thành công.");
            return jsonOk(responsePayload);
        } catch (Exception e) {
            log.error("Error saving manual T1.09 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu T1.09: " + e.getMessage());
            return jsonBadRequest(res);
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/t109/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false) Boolean exactPeriod) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return jsonOk(response);
        } catch (Exception e) {
            log.error("Error fetching T1.09 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.09: " + e.getMessage());
            return jsonServerError(err);
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/t109/data
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches(
                    "T1.09", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    () -> ensureLegacySeededT109(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_t109_student_research_summary WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod)
                );
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_t109_student_research_summary WHERE period_code = ?", normalizedPeriod);
            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return jsonOk(res);
        } catch (Exception e) {
            log.error("Error deleting T1.09 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu T1.09: " + e.getMessage());
            return jsonServerError(res);
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchT109(
            @PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch(
            "T1.09", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededT109(p),
            outcome -> recomputeT109FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildDataResponse(p)
        );
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchT109(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("T1.09", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchT109(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch(
            "T1.09", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeT109FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildDataResponse(p)
        );
    }

    private void ensureLegacySeededT109(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, research_students, total_students, research_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_t109_student_research_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int res = r.get("research_students") instanceof Number ? ((Number) r.get("research_students")).intValue() : 0;
            int tot = r.get("total_students") instanceof Number ? ((Number) r.get("total_students")).intValue() : 0;
            double rate = r.get("research_rate") instanceof Number ? ((Number) r.get("research_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                "T1.09", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_T109_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) res, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) { log.debug("ensureLegacySeededT109 notice: {}", e.getMessage()); }
    }

    private void recomputeT109FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t109_student_research_summary WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        SummaryRecord rec = new SummaryRecord();
        rec.periodCode = periodCode;
        rec.schoolYear = sy != null ? sy : resolveTemplateSchoolYear(null);
        rec.rowOrder = 1;
        rec.researchStudents = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        rec.totalStudents = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        rec.researchRate = agg.computedValue;
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %,d / %,d SV NCKH (%.2f%%).", activeBatches.size(), rec.researchStudents, rec.totalStudents, rec.researchRate)
            : (latest.notes != null ? latest.notes : "");
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_t109_student_research_summary WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_t109_student_research_summary SET " +
                "school_year = ?, row_order = ?, research_students = ?, total_students = ?, research_rate = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    setNullableInt(ps, 3, rec.researchStudents);
                    setNullableInt(ps, 4, rec.totalStudents);
                    setNullableDecimal(ps, 5, rec.researchRate);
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
                "INSERT INTO dbo.kpi_t109_student_research_summary " +
                "(period_code, school_year, row_order, research_students, total_students, research_rate, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.researchStudents);
                    setNullableInt(ps, 5, rec.totalStudents);
                    setNullableDecimal(ps, 6, rec.researchRate);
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
        if (rec.researchRate == null || rec.totalStudents == null || rec.researchStudents == null) return;
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        String note = String.format(
            "%sNăm học %s có %,d / %,d SV có đề tài hoặc công trình NCKH → Tỷ lệ T1.09: %.2f%%.",
            prefix, rec.schoolYear, rec.researchStudents, rec.totalStudents, rec.researchRate
        );
        syncToKpiDataPoints(rec.periodCode, rec.schoolYear, rec.researchRate, note, entrySource);
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.09' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.09 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for T1.09.", periodCode, schoolYear);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiT109Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiT109Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.09 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.09");
        res.put("active_period", targetPeriod);
        res.put("active_period_code", targetPeriod);

        String targetSchoolYear = normalizeSchoolYear(targetPeriod);
        List<Map<String, Object>> dbRows;
        if (targetSchoolYear != null) {
            dbRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 id, period_code, school_year, row_order, research_students, total_students, research_rate, " +
                "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
                "FROM dbo.kpi_t109_student_research_summary " +
                "WHERE period_code = ? OR school_year = ? " +
                "ORDER BY updated_at DESC, id DESC",
                targetPeriod, targetSchoolYear
            );
        } else {
            dbRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 id, period_code, school_year, row_order, research_students, total_students, research_rate, " +
                "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
                "FROM dbo.kpi_t109_student_research_summary " +
                "WHERE period_code = ? " +
                "ORDER BY updated_at DESC, id DESC",
                targetPeriod
            );
        }

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;

        if (!dbRows.isEmpty()) {
            Map<String, Object> row = dbRows.get(0);
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), targetPeriod);
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", Objects.toString(row.get("school_year"), targetSchoolYear != null ? targetSchoolYear : ""));
            jo.put("row_order", 1);

            putNullableInt(jo, "research_students", row.get("research_students"));
            putNullableInt(jo, "total_students", row.get("total_students"));
            putNullableDouble(jo, "research_rate", row.get("research_rate"));

            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);
            activeRow = jo;
        }

        res.put("rows", rowsArr);

        if (activeRow != null) {
            Object rate = activeRow.opt("research_rate");
            res.put("active_row", activeRow);
            res.put("active_period_code", activeRow.getString("period_code"));
            res.put("active_rate", rate != null ? rate : JSONObject.NULL);

            if (rate != null && rate != JSONObject.NULL) {
                String fileSrc = activeRow.optString("file_name", "Excel");
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: Năm học %s có %,d / %,d SV có đề tài hoặc công trình NCKH → Tỷ lệ T1.09: %.2f%%.",
                    fileSrc, activeRow.getString("school_year"),
                    activeRow.optInt("research_students", 0), activeRow.optInt("total_students", 0),
                    activeRow.optDouble("research_rate", 0.0)
                ));
            }

            String fileName = activeRow.optString("file_name", null);
            String uploadedAt = activeRow.optString("uploaded_at", null);
            String batchId = activeRow.optString("batch_id", null);
            if (fileName != null && !fileName.isEmpty()) res.put("file_name", fileName);
            if (uploadedAt != null && !uploadedAt.isEmpty()) res.put("uploaded_at", uploadedAt);
            if (batchId != null && !batchId.isEmpty()) res.put("batch_id", batchId);
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_rate", JSONObject.NULL);
        }

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededT109(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "T1.09", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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
        Integer researchStudents;
        Integer totalStudents;
        Double researchRate;
        String notes;
        String fileName;
        String batchId;
    }
}
