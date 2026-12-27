package com.kpi;

import jakarta.annotation.PostConstruct;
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
import org.springframework.jdbc.core.SqlParameterValue;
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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.DecimalFormat;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiG210Controller - Standalone REST endpoints for KPI G2.10:
 *   "Tỷ lệ GV cơ hữu/ SV (FTE)" = FTE GV / FTE SV (raw decimal, 4 decimal places)
 *
 * Reuses the Q7.01 FTE domain formula while keeping G2.10 storage isolated in
 * dbo.kpi_g210_fte_ratio_summary (migration V98). Enforces Policy 1A single-cycle
 * matching on both direct manual entry and Excel upload, supports exact_period
 * lookup, and syncs to dbo.kpi_data_points (cycle_id = 7, SCHOOLYEAR_YYYY-YYYY).
 */
@RestController
@RequestMapping({"/api/kpi/g210", "/kpi/g210"})
public class KpiG210Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiG210Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_g210_gv_co_huu_sv_fte.xlsx";
    private static final Pattern SCHOOL_YEAR_PATTERN = Pattern.compile("(20\\d{2}|19\\d{2})\\s*[-–_/]\\s*(20\\d{2}|19\\d{2})");
    private static final Pattern ANNUAL_YEAR_PATTERN = Pattern.compile("^(?:ANNUAL[_\\s-]*)?(20\\d{2}|19\\d{2})$", Pattern.CASE_INSENSITIVE);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_g210_fte_ratio_summary is managed via migration V98.
    }

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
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

    String normalizeAnnualYear(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        Matcher m = ANNUAL_YEAR_PATTERN.matcher(raw.trim());
        if (!m.matches()) return null;
        return m.group(1);
    }

    private String formatPeriodDisplay(String periodCode, String periodValue) {
        if (periodCode != null && periodCode.toUpperCase(Locale.ROOT).startsWith("ANNUAL_")) {
            return "Năm " + periodValue;
        }
        return "Năm học " + periodValue;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            String yr = normalizeAnnualYear(period);
            if (yr != null) {
                return "ANNUAL_" + yr;
            }
            return period.trim().toUpperCase(Locale.ROOT);
        }
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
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

    private String formatNumber(double val) {
        BigDecimal bd = BigDecimal.valueOf(val).stripTrailingZeros();
        if (bd.scale() <= 0) {
            return new DecimalFormat("#,##0").format(val);
        }
        return new DecimalFormat("#,##0.##").format(val);
    }

    private double round4(double val) {
        return BigDecimal.valueOf(val).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private double round2(double val) {
        return BigDecimal.valueOf(val).setScale(2, RoundingMode.HALF_UP).doubleValue();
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
    // 1. GET /kpi/g210/template
    // -------------------------------------------------------------------------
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
            byte[] dynamicData = buildFallbackWorkbook();
            return buildXlsxDownloadResponse(dynamicData);
        } catch (Exception e) {
            log.error("Error downloading G2.10 template", e);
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
            XSSFSheet sheet = wb.createSheet("G2.10 - Ty le GV co huu SV");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HOC VIEN CONG NGHE BUU CHINH VIEN THONG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0).setCellValue("Bieu mau nhap lieu KPI G2.10 - TY LE GIANG VIEN CO HUU / SINH VIEN (FTE)");

            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT",
                "Năm học",
                "Số GV cơ hữu (FTE GV)",
                "Tổng số SV (FTE SV)"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            Row r = sheet.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue("2025-2026");

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                "HUONG DAN SU DUNG BIEU MAU KPI G2.10 (CHU KY NAM HOC)",
                "1. Cong thuc: Ty le GV co huu / SV (FTE) = So GV co huu (FTE GV) / Tong so SV (FTE SV) (lam tron 4 chu so thap phan).",
                "2. Nhap day du ca 2 cot: So GV co huu (FTE GV) va Tong so SV (FTE SV) (> 0) cho dung nam hoc dang chon.",
                "3. Tai len file Excel de he thong tu dong tinh ty le va dong bo KPI G2.10."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/g210/upload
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
            String lowerName = originalFilename.toLowerCase(Locale.ROOT);
            if (!lowerName.endsWith(".xlsx") && !lowerName.endsWith(".xls")) {
                result.put("status", "ERROR");
                result.put("message", "Chỉ hỗ trợ định dạng tệp Excel (.xlsx hoặc .xls).");
                return jsonBadRequest(result);
            }

            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();
            Map<String, SummaryRecord> parsedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI G2.10.");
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
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI G2.10.");
                return jsonBadRequest(result);
            }

            // Enforce Policy 1A: strict single-cycle validation against selected KPI card period
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return jsonBadRequest(result);
            }

            if (batchLedgerService != null && parsedMap.size() == 1) {
                SummaryRecord rec = parsedMap.values().iterator().next();
                if (rec.fteLecturers != null && rec.fteStudents != null) {
                    KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                    incoming.kpiCode = "G2.10";
                    incoming.periodCode = rec.periodCode;
                    incoming.reportPeriodLabel = rec.schoolYear;
                    incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                    incoming.shortShape = KpiShortFormController.ShortShape.AVG_RATIO;
                    incoming.numerator = rec.fteLecturers;
                    incoming.denominator = rec.fteStudents;
                    incoming.sharedDenominator = sharedDenominator;
                    incoming.computedValue = rec.fteRatio;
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
                        dryRun, confirmWarnings, "GV/SV",
                        () -> ensureLegacySeededG210(rec.periodCode),
                        committed -> recomputeG210FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                        () -> buildDataResponse(rec.periodCode, true)
                    );
                }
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
            JSONObject responsePayload = buildDataResponse(targetPeriod, targetPeriod != null);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI G2.10 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return jsonOk(responsePayload);
        } catch (Exception e) {
            log.error("Error processing G2.10 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel G2.10: " + e.getMessage());
            return jsonBadRequest(result);
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("g2.10") || norm.contains("g210") || norm.contains("fte")
                    || norm.contains("gv co huu") || norm.contains("ty le") || norm.contains("tong hop")) {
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
        int colStt = 0, colYear = 1, colLecturers = 2, colStudents = 3, colRatio = 4, colNotes = -1;

        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundYearCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                String text = normalizeText(getCellString(row.getCell(c), evaluator));
                if (text.isEmpty() || text.length() > 90) continue;
                if (text.contains("nam hoc") || text.equals("nam")) {
                    foundYearCol = c;
                } else if (text.contains("gv") || text.contains("giang vien") || text.contains("sinh vien") || text.contains("sv")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam hoc") || h.equals("nam")) colYear = c;
                    else if ((h.contains("gv") || h.contains("giang vien")) && !h.contains("ty le") && !h.contains("sv") && !h.contains("sinh vien") && !h.contains("quy doi")) colLecturers = c;
                    else if ((h.contains("sv") || h.contains("sinh vien")) && !h.contains("ty le") && !h.contains("gv") && !h.contains("giang vien") && !h.contains("quy doi")) colStudents = c;
                    else if (h.contains("ty le") || h.contains("g2.10")) colRatio = c;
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

            String firstCol = normalizeText(getCellString(row.getCell(0), evaluator));
            if (firstCol.startsWith("ghi chu") || firstCol.startsWith("luu y")
                    || firstCol.startsWith("huong dan") || firstCol.startsWith("tong")) {
                break;
            }

            String yearRaw = getCellString(row.getCell(colYear), evaluator);
            String lecRaw = getCellString(row.getCell(colLecturers), evaluator);
            String stuRaw = getCellString(row.getCell(colStudents), evaluator);
            Double directRatioVal = (colRatio >= 0) ? parsePositiveDouble(row.getCell(colRatio), evaluator) : null;

            if (yearRaw.isEmpty() && lecRaw.isEmpty() && stuRaw.isEmpty() && directRatioVal == null) {
                continue;
            }
            // Skip pre-filled school-year rows with no values entered yet
            if (lecRaw.isEmpty() && stuRaw.isEmpty() && directRatioVal == null) {
                continue;
            }

            String sy = normalizeSchoolYear(yearRaw);
            String annualYr = (sy == null) ? normalizeAnnualYear(yearRaw) : null;
            if (sy == null && annualYr == null) {
                errors.add("Dòng " + (r + 1) + ": Năm học / Năm \"" + yearRaw + "\" không hợp lệ (định dạng chuẩn YYYY-YYYY, vd: 2025-2026 hoặc YYYY, vd: 2024).");
                continue;
            }

            String periodValue = (sy != null) ? sy : annualYr;
            String periodCode = (sy != null) ? ("SCHOOLYEAR_" + sy) : ("ANNUAL_" + annualYr);
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            String label = formatPeriodDisplay(periodCode, periodValue);

            if (lecRaw.isEmpty() && stuRaw.isEmpty()) {
                order++;
                Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);

                SummaryRecord rec = new SummaryRecord();
                rec.rowOrder = (stt != null && stt > 0) ? stt : order;
                rec.periodCode = periodCode;
                rec.schoolYear = periodValue;
                rec.fteLecturers = null;
                rec.fteStudents = null;
                rec.fteRatio = round4(directRatioVal);
                rec.studentsPerLecturer = (directRatioVal <= 1.0) ? round2(1.0 / directRatioVal) : null;
                rec.notes = note;
                parsedMap.put(periodCode, rec);
                continue;
            }

            Double fteLecturers = parsePositiveDouble(row.getCell(colLecturers), evaluator);
            Double fteStudents = parsePositiveDouble(row.getCell(colStudents), evaluator);

            if (fteLecturers == null || fteLecturers <= 0) {
                errors.add(label + ": Vui lòng nhập Số GV cơ hữu (FTE GV) hợp lệ (> 0).");
                continue;
            }
            if (fteStudents == null || fteStudents <= 0) {
                errors.add(label + ": Vui lòng nhập Tổng số SV (FTE SV) hợp lệ (> 0).");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);

            SummaryRecord rec = new SummaryRecord();
            rec.rowOrder = (stt != null && stt > 0) ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = periodValue;
            rec.fteLecturers = round2(fteLecturers);
            rec.fteStudents = round2(fteStudents);
            rec.fteRatio = round4(fteLecturers / fteStudents);
            rec.studentsPerLecturer = round2(fteStudents / fteLecturers);
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/g210/save (Direct Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String periodParam = payload.optString("period", "").trim();
            String rawSchoolYear = payload.optString("school_year", "").trim();

            String periodCode = null;
            String schoolYear = null;
            if (!rawSchoolYear.isEmpty()) {
                String sy = normalizeSchoolYear(rawSchoolYear);
                if (sy != null) {
                    schoolYear = sy;
                    periodCode = "SCHOOLYEAR_" + sy;
                } else {
                    String yr = normalizeAnnualYear(rawSchoolYear);
                    if (yr != null) {
                        schoolYear = yr;
                        periodCode = "ANNUAL_" + yr;
                    }
                }
            } else {
                String sy = normalizeSchoolYear(periodParam);
                if (sy != null) {
                    schoolYear = sy;
                    periodCode = "SCHOOLYEAR_" + sy;
                } else {
                    String yr = normalizeAnnualYear(periodParam);
                    if (yr != null) {
                        schoolYear = yr;
                        periodCode = "ANNUAL_" + yr;
                    }
                }
            }

            if (schoolYear == null || periodCode == null) {
                res.put("status", "ERROR");
                res.put("message", "Kỳ báo cáo / Năm học không hợp lệ. Vui lòng nhập theo định dạng YYYY-YYYY (ví dụ: 2025-2026) hoặc YYYY (ví dụ: 2024).");
                return jsonBadRequest(res);
            }

            // Policy 1A: ensure submitted school year / year matches selected KPI card period
            if (!periodParam.isEmpty()) {
                String cycleError = KpiPeriodValidationHelper.validateSingleCycle(periodParam, List.of(periodCode));
                if (cycleError != null) {
                    res.put("status", "ERROR");
                    res.put("message", cycleError);
                    return jsonBadRequest(res);
                }
            }

            boolean hasComponentFields =
                (payload.has("fte_lecturers") && !payload.isNull("fte_lecturers") && !String.valueOf(payload.opt("fte_lecturers")).trim().isEmpty())
                || (payload.has("fte_students") && !payload.isNull("fte_students") && !String.valueOf(payload.opt("fte_students")).trim().isEmpty());

            Double fteLecturers = parseJsonDouble(payload, "fte_lecturers");
            Double fteStudents = parseJsonDouble(payload, "fte_students");
            Double directRatio = parseJsonDouble(payload, "fte_ratio");
            if (directRatio == null) {
                directRatio = parseJsonDouble(payload, "actual_value");
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            SummaryRecord rec = new SummaryRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.notes = payload.optString("notes", "");
            rec.fileName = null;
            rec.batchId = batchId;

            String sourceMode;
            if (hasComponentFields) {
                if (fteLecturers == null || fteLecturers <= 0 || fteStudents == null || fteStudents <= 0) {
                    res.put("status", "ERROR");
                    res.put("message", "Số liệu G2.10 không hợp lệ: Số GV cơ hữu (FTE GV) > 0 và Tổng số SV (FTE SV) > 0.");
                    return jsonBadRequest(res);
                }
                rec.fteLecturers = round2(fteLecturers);
                rec.fteStudents = round2(fteStudents);
                rec.fteRatio = round4(fteLecturers / fteStudents);
                rec.studentsPerLecturer = round2(fteStudents / fteLecturers);
                sourceMode = "MANUAL_DIRECT";
            } else if (directRatio != null) {
                if (directRatio <= 0) {
                    res.put("status", "ERROR");
                    res.put("message", "Giá trị cuối KPI G2.10 không hợp lệ: Tỷ lệ G2.10 phải lớn hơn 0.");
                    return jsonBadRequest(res);
                }
                rec.fteLecturers = null;
                rec.fteStudents = null;
                rec.fteRatio = round4(directRatio);
                rec.studentsPerLecturer = (directRatio > 0 && directRatio <= 1.0) ? round2(1.0 / directRatio) : null;
                sourceMode = "MANUAL_FINAL_VALUE";
            } else {
                res.put("status", "ERROR");
                res.put("message", "Vui lòng nhập trực tiếp giá trị cuối (Tỷ lệ G2.10 > 0) hoặc nhập đủ Số GV cơ hữu (FTE GV) > 0 và Tổng số SV (FTE SV) > 0.");
                return jsonBadRequest(res);
            }

            upsertRecord(rec, sourceMode, uploadedBy);
            syncRecordToKpiDataPoints(rec, sourceMode, null);
            invalidateKpiCache();

            String periodLabel = formatPeriodDisplay(rec.periodCode, rec.schoolYear).toLowerCase(Locale.ROOT);
            String svPerGvSuffix = rec.studentsPerLecturer != null
                    ? String.format(", ≈ 1 GV : %s SV", formatNumber(rec.studentsPerLecturer))
                    : "";

            JSONObject responsePayload = buildDataResponse(periodCode, true);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", String.format(
                    "Đã lưu và đồng bộ số liệu KPI G2.10 %s (Tỷ lệ: %.4f%s).",
                    periodLabel, rec.fteRatio, svPerGvSuffix
            ));
            return jsonOk(responsePayload);
        } catch (Exception e) {
            log.error("Error saving manual G2.10 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu G2.10: " + e.getMessage());
            return jsonBadRequest(res);
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/g210/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false, defaultValue = "true") boolean exactPeriod) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod, exactPeriod && normalizedPeriod != null);
            response.put("status", "SUCCESS");
            return jsonOk(response);
        } catch (Exception e) {
            log.error("Error fetching G2.10 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu G2.10: " + e.getMessage());
            return jsonServerError(err);
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/g210/data
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            if (period == null || period.trim().isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Vui lòng cung cấp kỳ báo cáo cần xóa.");
                return jsonBadRequest(res);
            }

            String normalizedPeriod = normalizePeriod(period, null);
            if (batchLedgerService != null && normalizedPeriod != null) {
                return batchLedgerService.executeDeleteAllBatches(
                    "G2.10", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.AVG_RATIO, actorId, actorName,
                    () -> ensureLegacySeededG210(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod, true)
                );
            }
            int deleted = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?",
                normalizedPeriod
            );
            invalidateKpiCache();

            String label = KpiPeriodValidationHelper.formatDisplayLabel(normalizedPeriod);
            JSONObject responsePayload = buildDataResponse(normalizedPeriod, true);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("deleted", deleted);
            responsePayload.put("deleted_count", deleted);
            responsePayload.put("period_code", normalizedPeriod);
            responsePayload.put("message", "Đã xóa dữ liệu nhập thủ công KPI G2.10 cho " + label + ".");
            return jsonOk(responsePayload);
        } catch (Exception e) {
            log.error("Error deleting G2.10 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu G2.10: " + e.getMessage());
            return jsonServerError(res);
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchG210(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("G2.10", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.AVG_RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededG210(p),
            outcome -> recomputeG210FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p, true));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchG210(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("G2.10", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p, true));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchG210(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return jsonBadRequest(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng."));
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("G2.10", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.AVG_RATIO,
            body, outcome -> recomputeG210FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p, true));
    }

    private void ensureLegacySeededG210(String periodCode) {
        if (batchLedgerService == null || periodCode == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, fte_lecturers, fte_students, fte_ratio, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            if (!(r.get("fte_lecturers") instanceof Number) || !(r.get("fte_students") instanceof Number)) return;
            double fteL = ((Number) r.get("fte_lecturers")).doubleValue();
            double fteS = ((Number) r.get("fte_students")).doubleValue();
            double ratio = r.get("fte_ratio") instanceof Number ? ((Number) r.get("fte_ratio")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("G2.10", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_G210_" + periodCode),
                KpiShortFormController.ShortShape.AVG_RATIO, fteL, fteS, ratio, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededG210 notice: {}", e.getMessage()); }
    }

    private void recomputeG210FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.numerator == null || agg.denominator == null || agg.denominator <= 0) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        String yr = sy != null ? sy : normalizeAnnualYear(periodCode);
        SummaryRecord rec = new SummaryRecord();
        rec.periodCode = periodCode;
        rec.schoolYear = yr != null ? yr : periodCode;
        rec.rowOrder = 1;
        rec.fteLecturers = round2(agg.numerator);
        rec.fteStudents = round2(agg.denominator);
        rec.fteRatio = round4(rec.fteLecturers / rec.fteStudents);
        rec.studentsPerLecturer = rec.fteLecturers > 0 ? round2(rec.fteStudents / rec.fteLecturers) : null;
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %s GV cơ hữu / %s SV = %.4f.", activeBatches.size(), formatNumber(rec.fteLecturers), formatNumber(rec.fteStudents), rec.fteRatio)
            : (latest.notes != null ? latest.notes : "");
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    // -------------------------------------------------------------------------
    // Persistence & Response Helpers
    // -------------------------------------------------------------------------

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g210_fte_ratio_summary SET " +
                "school_year = ?, row_order = ?, fte_lecturers = ?, fte_students = ?, fte_ratio = ?, students_per_lecturer = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    setNullableDecimal(ps, 3, rec.fteLecturers);
                    setNullableDecimal(ps, 4, rec.fteStudents);
                    setNullableDecimal(ps, 5, rec.fteRatio);
                    setNullableDecimal(ps, 6, rec.studentsPerLecturer);
                    ps.setString(7, sourceMode);
                    ps.setNString(8, rec.notes != null ? rec.notes : "");
                    if (rec.fileName == null || rec.fileName.trim().isEmpty()) {
                        ps.setNull(9, Types.NVARCHAR);
                    } else {
                        ps.setNString(9, rec.fileName.trim());
                    }
                    setNullableInt(ps, 10, uploadedBy);
                    ps.setString(11, rec.batchId);
                    ps.setLong(12, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g210_fte_ratio_summary " +
                "(period_code, school_year, row_order, fte_lecturers, fte_students, fte_ratio, students_per_lecturer, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableDecimal(ps, 4, rec.fteLecturers);
                    setNullableDecimal(ps, 5, rec.fteStudents);
                    setNullableDecimal(ps, 6, rec.fteRatio);
                    setNullableDecimal(ps, 7, rec.studentsPerLecturer);
                    ps.setString(8, sourceMode);
                    ps.setNString(9, rec.notes != null ? rec.notes : "");
                    if (rec.fileName == null || rec.fileName.trim().isEmpty()) {
                        ps.setNull(10, Types.NVARCHAR);
                    } else {
                        ps.setNString(10, rec.fileName.trim());
                    }
                    setNullableInt(ps, 11, uploadedBy);
                    ps.setString(12, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(SummaryRecord rec, String entrySource, String fileName) {
        if (rec.fteRatio == null) return;
        String periodDisplay = formatPeriodDisplay(rec.periodCode, rec.schoolYear);
        String svPerGvSuffix = rec.studentsPerLecturer != null
                ? String.format(" (≈ 1 GV : %s SV)", formatNumber(rec.studentsPerLecturer))
                : "";
        String note;
        if (rec.fteLecturers == null || rec.fteStudents == null) {
            String prefix = (fileName != null && !fileName.trim().isEmpty())
                    ? String.format("[Từ tệp \"%s\"]: ", fileName.trim())
                    : "[Nhập trực tiếp giá trị cuối]: ";
            note = String.format(
                "%s%s: Tỷ lệ G2.10 = %.4f%s.",
                prefix, periodDisplay, rec.fteRatio, svPerGvSuffix
            );
        } else {
            String prefix = (fileName != null && !fileName.trim().isEmpty())
                    ? String.format("[Từ tệp \"%s\"]: ", fileName.trim())
                    : "[Nhập trực tiếp]: ";
            note = String.format(
                "%s%s: GV cơ hữu (FTE) = %s / Tổng SV (FTE) = %s → Tỷ lệ G2.10: %.4f%s.",
                prefix, periodDisplay,
                formatNumber(rec.fteLecturers), formatNumber(rec.fteStudents),
                rec.fteRatio, svPerGvSuffix
            );
        }
        syncToKpiDataPoints(rec.periodCode, rec.schoolYear, rec.fteRatio, note, entrySource);
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'G2.10' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition G2.10 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 pi.period_id " +
                    "FROM dbo.period_instances pi " +
                    "LEFT JOIN dbo.kpi_definitions kd ON kd.kpi_id = ? " +
                    "WHERE pi.period_code = ? OR pi.period_code = ? " +
                    "ORDER BY CASE WHEN pi.cycle_id = kd.cycle_id THEN 0 ELSE 1 END, pi.period_id DESC",
                    Integer.class, kpiId, periodCode, schoolYear
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for G2.10.", periodCode, schoolYear);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiG210Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, toNVarChar(notes), entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiG210Controller', 1)",
                    kpiId, periodId, actualValue, toNVarChar(notes), entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI G2.10 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod, boolean exactPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "G2.10");
        res.put("active_period", targetPeriod != null ? targetPeriod : JSONObject.NULL);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, fte_lecturers, fte_students, fte_ratio, students_per_lecturer, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_g210_fte_ratio_summary ORDER BY school_year DESC"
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

            putNullableDouble(jo, "fte_lecturers", row.get("fte_lecturers"));
            putNullableDouble(jo, "fte_students", row.get("fte_students"));
            putNullableDouble(jo, "fte_ratio", row.get("fte_ratio"));
            putNullableDouble(jo, "students_per_lecturer", row.get("students_per_lecturer"));

            jo.put("source_mode", Objects.toString(row.get("source_mode"), "MANUAL_DIRECT"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (targetPeriod != null && pCode.equalsIgnoreCase(targetPeriod)) {
                activeRow = jo;
            }
            if (latestRow == null) {
                latestRow = jo;
                latestFileName = jo.optString("file_name", null);
                latestUploadedAt = jo.optString("uploaded_at", null);
                latestBatchId = jo.optString("batch_id", null);
            }
        }

        JSONObject selected = exactPeriod ? activeRow : (activeRow != null ? activeRow : latestRow);
        res.put("rows", rowsArr);

        if (selected != null) {
            Object ratio = selected.opt("fte_ratio");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_rate", ratio != null ? ratio : JSONObject.NULL);
            res.put("active_value", ratio != null ? ratio : JSONObject.NULL);

            if (ratio != null && ratio != JSONObject.NULL) {
                String srcMode = selected.optString("source_mode", "MANUAL_DIRECT");
                String fileSrc = selected.optString("file_name", "");
                String periodDisplay = formatPeriodDisplay(selected.getString("period_code"), selected.getString("school_year"));
                String svPerGvSuffix = (!selected.isNull("students_per_lecturer"))
                        ? String.format(" (≈ 1 GV : %s SV)", formatNumber(selected.optDouble("students_per_lecturer", 0.0)))
                        : "";
                boolean hasComponents = !selected.isNull("fte_lecturers") && !selected.isNull("fte_students");
                if (hasComponents) {
                    String prefix = ("EXCEL_UPLOAD".equalsIgnoreCase(srcMode) && !fileSrc.isEmpty())
                            ? String.format("[Từ \"%s\"]: ", fileSrc)
                            : "[Nhập trực tiếp]: ";
                    res.put("calc_note", String.format(
                        "%s%s có %s GV cơ hữu / %s SV → Tỷ lệ G2.10: %.4f%s.",
                        prefix, periodDisplay,
                        formatNumber(selected.optDouble("fte_lecturers", 0.0)),
                        formatNumber(selected.optDouble("fte_students", 0.0)),
                        selected.optDouble("fte_ratio", 0.0),
                        svPerGvSuffix
                    ));
                } else {
                    String prefix = ("EXCEL_UPLOAD".equalsIgnoreCase(srcMode) && !fileSrc.isEmpty())
                            ? String.format("[Từ \"%s\"]: ", fileSrc)
                            : "[Nhập trực tiếp giá trị cuối]: ";
                    res.put("calc_note", String.format(
                        "%s%s: Tỷ lệ G2.10 = %.4f%s.",
                        prefix, periodDisplay,
                        selected.optDouble("fte_ratio", 0.0),
                        svPerGvSuffix
                    ));
                }
            }
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_period_code", targetPeriod != null ? targetPeriod : JSONObject.NULL);
            res.put("active_rate", JSONObject.NULL);
            res.put("active_value", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededG210(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "G2.10", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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

    private void putNullableDouble(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).doubleValue());
        else jo.put(key, JSONObject.NULL);
    }

    private Double parseJsonDouble(JSONObject payload, String key) {
        if (!payload.has(key) || payload.isNull(key)) return null;
        Object obj = payload.opt(key);
        if (obj instanceof Number n) {
            return n.doubleValue();
        }
        String raw = String.valueOf(obj).replaceAll("\\s+", "").trim();
        if (raw.isEmpty()) return null;
        // Support comma as decimal separator when no dot is present (e.g. "618,5")
        if (raw.contains(",") && !raw.contains(".")) {
            raw = raw.replace(',', '.');
        } else {
            raw = raw.replace(",", "");
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return null;
        }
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

    private Double parsePositiveDouble(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double d = cv.getNumberValue();
                return d > 0 ? d : null;
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().replaceAll("\\s+", "").trim();
                if (s.isEmpty()) return null;
                if (s.contains(",") && !s.contains(".")) {
                    s = s.replace(',', '.');
                } else {
                    s = s.replace(",", "");
                }
                double d = Double.parseDouble(s);
                return d > 0 ? d : null;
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
        Double fteLecturers;
        Double fteStudents;
        Double fteRatio;
        Double studentsPerLecturer;
        String notes;
        String fileName;
        String batchId;
    }
}
