package com.kpi;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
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
 * KpiD802Controller - Independent REST endpoints for KPI D8.02 (GV) and KPI D8.03 (SV) (P. Giáo vụ)
 * - D8.02 (/kpi/d802/*): "Tỷ lệ GV sử dụng LMS thường xuyên" = GV truy cập > 1 lần/tuần / tổng GV × 100%
 *   Template: mau_d802_gv_su_dung_lms.xlsx (sheets: "D8.02 - Giang vien", "Huongdan")
 * - D8.03 (/kpi/d803/*): "Tỷ lệ SV truy cập LMS trung bình mỗi tuần" = SV truy cập > 1 lần/tuần / tổng SV × 100%
 *   Template: mau_d803_sv_truy_cap_lms.xlsx (sheets: "D8.03 - Sinh vien", "Huongdan")
 * Chu kỳ: Học kỳ (Semester, cycle_id = 6, e.g. TERM_2025-2026_HK1)
 */
@RestController
@RequestMapping({"/api/kpi/d802", "/kpi/d802", "/api/kpi/d803", "/kpi/d803"})
public class KpiD802Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiD802Controller.class);
    private static final String D802_TEMPLATE_FILENAME = "mau_d802_gv_su_dung_lms.xlsx";
    private static final String D803_TEMPLATE_FILENAME = "mau_d803_sv_truy_cap_lms.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_d802_d803_lms_usage is managed via migration V54.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(raw.trim());
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private String normalizeSemester(String raw) {
        if (raw == null) return null;
        String clean = raw.trim().toUpperCase();
        if (clean.isEmpty()) return null;
        if (clean.matches("^(HK)?1$") || clean.contains("SEMESTER_1") || clean.contains("HỌC KỲ 1") || clean.contains("HOC KY 1")) {
            return "HK1";
        }
        if (clean.matches("^(HK)?2$") || clean.contains("SEMESTER_2") || clean.contains("HỌC KỲ 2") || clean.contains("HOC KY 2")) {
            return "HK2";
        }
        if (clean.matches("^(HK)?3$") || clean.contains("SEMESTER_3") || clean.contains("HỌC KỲ 3") || clean.contains("HOC KY 3")
                || clean.contains("HÈ") || clean.contains("HE") || clean.contains("SUMMER")) {
            return "HK3";
        }
        Matcher m = Pattern.compile("HK\\s*([123])").matcher(clean);
        return m.find() ? ("HK" + m.group(1)) : null;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String clean = period.trim().toUpperCase();
            String sy = normalizeSchoolYear(clean);
            String sem = normalizeSemester(clean);
            if (sy != null && sem != null) {
                return "TERM_" + sy + "_" + sem;
            }
            if (clean.startsWith("TERM_") || clean.startsWith("SEMESTER_")) {
                return clean;
            }
            if (sy != null) {
                return "TERM_" + sy + "_HK1";
            }
            return clean;
        }
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
        }
        return "TERM_2025-2026_HK1";
    }

    private String normalizeKpiCode(String kpiCode) {
        if (kpiCode != null && kpiCode.trim().equalsIgnoreCase("D8.03")) {
            return "D8.03";
        }
        return "D8.02";
    }

    private String resolveKpiCode(HttpServletRequest request, String explicitKpiCode) {
        if (explicitKpiCode != null && !explicitKpiCode.trim().isEmpty()) {
            return normalizeKpiCode(explicitKpiCode);
        }
        if (request != null && request.getRequestURI() != null
                && request.getRequestURI().toLowerCase().contains("d803")) {
            return "D8.03";
        }
        return "D8.02";
    }

    private String getTemplateFilename(String activeKpi) {
        return "D8.03".equals(activeKpi) ? D803_TEMPLATE_FILENAME : D802_TEMPLATE_FILENAME;
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/d802/template & /kpi/d803/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            HttpServletRequest request,
            @RequestParam(value = "kpi_code", required = false) String kpiCode) {
        String activeKpi = resolveKpiCode(request, kpiCode);
        String filename = getTemplateFilename(activeKpi);
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + filename,
                "public/templates/" + filename
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    return buildXlsxDownloadResponse(data, filename);
                }
            }
            byte[] dynamicData = buildFallbackWorkbook(activeKpi);
            return buildXlsxDownloadResponse(dynamicData, filename);
        } catch (Exception e) {
            log.error("Error downloading {} template", activeKpi, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data, String filename) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildFallbackWorkbook(String activeKpi) throws Exception {
        boolean isD803 = "D8.03".equals(activeKpi);
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[][] semesters = {
                {"1", "HK1", "2024-2025"}, {"2", "HK2", "2024-2025"},
                {"3", "HK1", "2025-2026"}, {"4", "HK2", "2025-2026"}, {"5", "HK3", "2025-2026"},
                {"6", "HK1", "2026-2027"}, {"7", "HK2", "2026-2027"}, {"8", "HK3", "2026-2027"}
            };
            if (isD803) {
                createFallbackDataSheet(wb, "D8.03 - Sinh vien",
                        "Biểu mẫu nhập liệu KPI D8.03 — TỶ LỆ SINH VIÊN TRUY CẬP LMS TRUNG BÌNH MỖI TUẦN",
                        "Số SV truy cập > 1 lần/tuần (*)", "Tổng số SV (*)", "Tỷ lệ D8.03 (%)", semesters);
            } else {
                createFallbackDataSheet(wb, "D8.02 - Giang vien",
                        "Biểu mẫu nhập liệu KPI D8.02 — TỶ LỆ GIẢNG VIÊN SỬ DỤNG LMS THƯỜNG XUYÊN",
                        "Số GV truy cập > 1 lần/tuần (*)", "Tổng số GV (*)", "Tỷ lệ D8.02 (%)", semesters);
            }
            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = isD803
                ? new String[]{
                    "HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG",
                    "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.03 — TỶ LỆ SINH VIÊN TRUY CẬP LMS TRUNG BÌNH MỖI TUẦN",
                    "1. Nhập Số SV truy cập > 1 lần/tuần và Tổng số SV theo từng học kỳ tại sheet 'D8.03 - Sinh vien'.",
                    "2. Tải lên tệp .xlsx để hệ thống tự động tính tỷ lệ % và đồng bộ KPI D8.03."
                }
                : new String[]{
                    "HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG",
                    "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.02 — TỶ LỆ GIẢNG VIÊN SỬ DỤNG LMS THƯỜNG XUYÊN",
                    "1. Nhập Số GV truy cập > 1 lần/tuần và Tổng số GV theo từng học kỳ tại sheet 'D8.02 - Giang vien'.",
                    "2. Tải lên tệp .xlsx để hệ thống tự động tính tỷ lệ % và đồng bộ KPI D8.02."
                };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private void createFallbackDataSheet(XSSFWorkbook wb, String sheetName, String title,
                                         String activeHeader, String totalHeader, String rateHeader,
                                         String[][] semesters) {
        XSSFSheet sheet = wb.createSheet(sheetName);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
        sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
        sheet.createRow(1).createCell(0).setCellValue(title);
        Row hdr = sheet.createRow(3);
        String[] headers = {"Học kỳ", "Năm học", activeHeader.replace(" (*)", ""), totalHeader.replace(" (*)", "")};
        for (int i = 0; i < headers.length; i++) {
            hdr.createCell(i).setCellValue(headers[i]);
        }
        for (int i = 0; i < semesters.length; i++) {
            int rIdx = 4 + i;
            Row r = sheet.createRow(rIdx);
            r.createCell(0).setCellValue(semesters[i][1]);
            r.createCell(1).setCellValue(semesters[i][2]);
        }
        DataValidationHelper dvHelper = sheet.getDataValidationHelper();
        DataValidationConstraint semConstraint = dvHelper.createExplicitListConstraint(new String[]{"HK1", "HK2", "HK3"});
        CellRangeAddressList semRange = new CellRangeAddressList(4, 4 + semesters.length - 1, 0, 0);
        DataValidation semValidation = dvHelper.createValidation(semConstraint, semRange);
        semValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
        semValidation.setShowErrorBox(true);
        semValidation.createErrorBox("Học kỳ không hợp lệ", "Vui lòng chọn đúng Học kỳ trong danh sách: HK1, HK2 hoặc HK3.");
        sheet.addValidationData(semValidation);
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/d802/upload & /kpi/d803/upload
    //    Parses only the target KPI sheet ("D8.02 - Giang vien" or "D8.03 - Sinh vien")
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadUsageExcel(
            HttpServletRequest request,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", required = false) String kpiCode,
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
        String activeKpi = resolveKpiCode(request, kpiCode);
        boolean isD803 = "D8.03".equals(activeKpi);
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : getTemplateFilename(activeKpi);
            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();

            Map<String, LmsUsageRecord> mergedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

                String[] targetKeywords = isD803
                        ? new String[]{"d8.03", "d803", "sinh vien", "sinh viên", "sv"}
                        : new String[]{"d8.02", "d802", "giang vien", "giảng viên", "gv"};
                String[] otherKeywords = isD803
                        ? new String[]{"d8.02", "d802", "giang vien", "giảng viên", "gv"}
                        : new String[]{"d8.03", "d803", "sinh vien", "sinh viên", "sv"};

                Sheet targetSheet = findTargetSheet(workbook, targetKeywords, otherKeywords);
                if (targetSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", isD803
                            ? "Không tìm thấy sheet dữ liệu hợp lệ cho KPI D8.03 (Sinh viên). Vui lòng dùng file mẫu D8.03."
                            : "Không tìm thấy sheet dữ liệu hợp lệ cho KPI D8.02 (Giảng viên). Vui lòng dùng file mẫu D8.02.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                parseUsageSheet(targetSheet, evaluator, !isD803, mergedMap, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (mergedMap.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI " + activeKpi + ".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, mergedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && mergedMap.size() == 1) {
                LmsUsageRecord rec = mergedMap.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = activeKpi;
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.semester + " (" + rec.schoolYear + ")";
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = isD803 ? (rec.activeStudents != null ? (double) rec.activeStudents : 0.0)
                                            : (rec.activeLecturers != null ? (double) rec.activeLecturers : 0.0);
                incoming.denominator = isD803 ? (rec.totalStudents != null ? (double) rec.totalStudents : 0.0)
                                              : (rec.totalLecturers != null ? (double) rec.totalLecturers : 0.0);
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = isD803 ? rec.studentRate : rec.lecturerRate;
                incoming.rowCount = 1;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.notes = isD803 ? rec.studentNotes : rec.lecturerNotes;
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%", () -> ensureLegacySeededD802(activeKpi, rec.periodCode),
                    committed -> recomputeD802FromActiveBatches(activeKpi, rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode, activeKpi));
            }

            String lastPeriodCode = null;
            for (LmsUsageRecord rec : mergedMap.values()) {
                rec.fileName = originalFilename;
                rec.batchId = batchId;
                upsertUsageRecord(rec, "EXCEL_UPLOAD", uploadedBy, true);
                syncRecordToKpiDataPoints(rec, activeKpi, "EXCEL_UPLOAD", originalFilename);
                lastPeriodCode = rec.periodCode;
            }

            invalidateKpiCache();

            String targetPeriod = normalizePeriod(period, lastPeriodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod, activeKpi);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI " + activeKpi + " thành công (" + mergedMap.size() + " học kỳ).");
            responsePayload.put("uploaded_count", mergedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing {} Excel upload", activeKpi, e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private Sheet findTargetSheet(Workbook wb, String[] targetKeywords, String[] otherKeywords) {
        // 1. Prefer exact keyword match for the requested KPI
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase();
            if (name.contains("huong dan") || name.contains("hướng dẫn") || name.contains("huongdan")) {
                continue;
            }
            for (String kw : targetKeywords) {
                if (name.contains(kw)) {
                    return wb.getSheetAt(i);
                }
            }
        }
        // 2. Fallback to first non-guide sheet ONLY if it doesn't explicitly belong to the other KPI
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase();
            if (name.contains("huong dan") || name.contains("hướng dẫn") || name.contains("huongdan")) {
                continue;
            }
            boolean belongsToOther = false;
            for (String kw : otherKeywords) {
                if (name.contains(kw)) {
                    belongsToOther = true;
                    break;
                }
            }
            if (!belongsToOther) {
                return wb.getSheetAt(i);
            }
        }
        return null;
    }

    private void parseUsageSheet(Sheet sheet, FormulaEvaluator evaluator, boolean isLecturerTab,
                                 Map<String, LmsUsageRecord> mergedMap, List<String> validationErrors) {
        int headerRowIdx = -1;
        int colStt = 0;
        int colSem = 1;
        int colYear = 2;
        int colActive = 3;
        int colTotal = 4;
        int colNotes = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean foundSem = false;
            boolean foundYear = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                if (val.contains("học kỳ") || val.contains("hoc ky")) foundSem = true;
                if (val.contains("năm học") || val.contains("nam hoc")) foundYear = true;
            }
            if (foundSem && foundYear) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("stt")) colStt = c;
                    else if (val.contains("học kỳ") || val.contains("hoc ky")) colSem = c;
                    else if (val.contains("năm học") || val.contains("nam hoc")) colYear = c;
                    else if (val.contains("truy cập") || val.contains("truy cap")) colActive = c;
                    else if ((val.contains("tổng") || val.contains("tong")) && !val.contains("tỷ lệ") && !val.contains("%")) colTotal = c;
                    else if (val.contains("ghi chú") || val.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3; // Default 0-based row 3 (Excel row 4)
        }

        String tabLabel = isLecturerTab ? "Tab D8.02 (GV)" : "Tab D8.03 (SV)";

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String sttRaw = getCellString(row.getCell(colStt), evaluator);
            String semRaw = getCellString(row.getCell(colSem), evaluator);
            String yearRaw = getCellString(row.getCell(colYear), evaluator);

            if (sttRaw.toLowerCase().startsWith("ghi chú") || semRaw.toLowerCase().startsWith("ghi chú")) {
                break;
            }

            String activeStr = getCellString(row.getCell(colActive), evaluator);
            String totalStr = getCellString(row.getCell(colTotal), evaluator);
            String rowNote = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            // Skip unfilled semester rows
            if (activeStr.isEmpty() && totalStr.isEmpty()) {
                continue;
            }

            String semester = normalizeSemester(semRaw);
            String schoolYear = normalizeSchoolYear(yearRaw);
            if (semester == null) {
                validationErrors.add(tabLabel + " - Dòng " + (r + 1) + ": Học kỳ (\"" + semRaw + "\") không hợp lệ. Vui lòng chọn HK1, HK2 hoặc HK3.");
                continue;
            }
            if (schoolYear == null) {
                validationErrors.add(tabLabel + " - Dòng " + (r + 1) + ": Năm học (\"" + yearRaw + "\") không đúng định dạng YYYY-YYYY.");
                continue;
            }

            Integer activeVal = parseNonNegativeInt(row.getCell(colActive), evaluator);
            Integer totalVal = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);

            if (activeVal == null || totalVal == null) {
                validationErrors.add(tabLabel + " - " + semester + " (" + schoolYear + "): Số truy cập và Tổng số phải là số nguyên không âm.");
                continue;
            }
            if (totalVal <= 0) {
                validationErrors.add(tabLabel + " - " + semester + " (" + schoolYear + "): Tổng số phải lớn hơn 0.");
                continue;
            }
            if (activeVal > totalVal) {
                validationErrors.add(tabLabel + " - " + semester + " (" + schoolYear + "): Số truy cập (" + activeVal + ") không được vượt quá Tổng số (" + totalVal + ").");
                continue;
            }

            double rate = Math.round(((double) activeVal / totalVal) * 10000.0) / 100.0;
            String periodCode = "TERM_" + schoolYear + "_" + semester;

            LmsUsageRecord rec = mergedMap.computeIfAbsent(periodCode, k -> {
                LmsUsageRecord nr = new LmsUsageRecord();
                nr.periodCode = periodCode;
                nr.semester = semester;
                nr.schoolYear = schoolYear;
                nr.rowOrder = sttVal != null ? sttVal : (mergedMap.size() + 1);
                return nr;
            });

            if (isLecturerTab) {
                rec.activeLecturers = activeVal;
                rec.totalLecturers = totalVal;
                rec.lecturerRate = rate;
                rec.lecturerNotes = rowNote;
            } else {
                rec.activeStudents = activeVal;
                rec.totalStudents = totalVal;
                rec.studentRate = rate;
                rec.studentNotes = rowNote;
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/d802/save & /kpi/d803/save
    //    Independent quick summary input from the modal
    // -------------------------------------------------------------------------
    @PostMapping("/save")
    public ResponseEntity<String> saveManualSummary(HttpServletRequest request, @RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body != null && !body.isBlank() ? body : "{}");
            String activeKpi = resolveKpiCode(request, payload.optString("kpi_code", ""));
            boolean isD803 = "D8.03".equals(activeKpi);
            String periodCode = normalizePeriod(payload.optString("period", ""), null);

            String[] parts = extractSemesterAndYear(periodCode);
            String semester = parts[0];
            String schoolYear = parts[1];

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            LmsUsageRecord rec = new LmsUsageRecord();
            rec.periodCode = periodCode;
            rec.semester = semester;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;

            if (isD803) {
                Integer totalStudents = payload.has("total_students") && !payload.isNull("total_students") && !payload.optString("total_students", "").isBlank()
                        ? payload.getInt("total_students") : null;
                Integer activeStudents = payload.has("active_students") && !payload.isNull("active_students") && !payload.optString("active_students", "").isBlank()
                        ? payload.getInt("active_students") : null;
                if (totalStudents == null || activeStudents == null || totalStudents <= 0 || activeStudents < 0 || activeStudents > totalStudents) {
                    res.put("status", "ERROR");
                    res.put("message", "Số liệu SV (D8.03) không hợp lệ: Tổng SV > 0 và 0 ≤ Số SV đạt ≤ Tổng SV.");
                    return ResponseEntity.badRequest().body(res.toString());
                }
                rec.totalStudents = totalStudents;
                rec.activeStudents = activeStudents;
                rec.studentRate = Math.round(((double) activeStudents / totalStudents) * 10000.0) / 100.0;
                rec.studentNotes = payload.optString("notes", "");
            } else {
                Integer totalLecturers = payload.has("total_lecturers") && !payload.isNull("total_lecturers") && !payload.optString("total_lecturers", "").isBlank()
                        ? payload.getInt("total_lecturers") : null;
                Integer activeLecturers = payload.has("active_lecturers") && !payload.isNull("active_lecturers") && !payload.optString("active_lecturers", "").isBlank()
                        ? payload.getInt("active_lecturers") : null;
                if (totalLecturers == null || activeLecturers == null || totalLecturers <= 0 || activeLecturers < 0 || activeLecturers > totalLecturers) {
                    res.put("status", "ERROR");
                    res.put("message", "Số liệu GV (D8.02) không hợp lệ: Tổng GV > 0 và 0 ≤ Số GV đạt ≤ Tổng GV.");
                    return ResponseEntity.badRequest().body(res.toString());
                }
                rec.totalLecturers = totalLecturers;
                rec.activeLecturers = activeLecturers;
                rec.lecturerRate = Math.round(((double) activeLecturers / totalLecturers) * 10000.0) / 100.0;
                rec.lecturerNotes = payload.optString("notes", "");
            }

            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertUsageRecord(rec, "MANUAL_SUMMARY", uploadedBy, true);
            syncRecordToKpiDataPoints(rec, activeKpi, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode, activeKpi);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu " + activeKpi + " thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual D8.02/D8.03 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/d802/data & /kpi/d803/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getUsageData(
            HttpServletRequest request,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", required = false) String kpiCode) {
        String activeKpi = resolveKpiCode(request, kpiCode);
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod, activeKpi);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching {} data", activeKpi, e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu " + activeKpi + ": " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/d802/data & /kpi/d803/data
    //    Clears only the requested KPI side without deleting the other KPI's data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteUsageData(
            HttpServletRequest request,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", required = false) String kpiCode,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        String activeKpi = resolveKpiCode(request, kpiCode);
        boolean isD803 = "D8.03".equals(activeKpi);
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches(activeKpi, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededD802(activeKpi, normalizedPeriod),
                    () -> { clearUsageSide(normalizedPeriod, isD803); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod, activeKpi));
            }
            int affected = clearUsageSide(normalizedPeriod, isD803);
            res.put("status", "SUCCESS");
            res.put("kpi_code", activeKpi);
            res.put("deleted", affected);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting {} data", activeKpi, e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu " + activeKpi + ": " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchD802(HttpServletRequest request, @PathVariable("batchId") String batchId,
            @RequestParam("period") String period, @RequestParam(value = "kpi_code", required = false) String kpiCode,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String activeKpi = resolveKpiCode(request, kpiCode);
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch(activeKpi, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededD802(activeKpi, p),
            outcome -> recomputeD802FromActiveBatches(activeKpi, p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p, activeKpi));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchD802(HttpServletRequest request, @PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String activeKpi = resolveKpiCode(request, body != null && body.get("kpi_code") != null ? String.valueOf(body.get("kpi_code")) : null);
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch(activeKpi, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p, activeKpi));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchD802(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String activeKpi = resolveKpiCode(request, body != null && body.get("kpi_code") != null ? String.valueOf(body.get("kpi_code")) : null);
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch(activeKpi, p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeD802FromActiveBatches(activeKpi, p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p, activeKpi));
    }

    private int clearUsageSide(String normalizedPeriod, boolean isD803) {
        int affected;
        if (isD803) {
            affected = jdbcTemplate.update(
                    "UPDATE dbo.kpi_d802_d803_lms_usage SET total_students = NULL, active_students = NULL, student_rate = NULL, student_notes = NULL, updated_at = SYSDATETIME() WHERE period_code = ?",
                    normalizedPeriod
            );
        } else {
            affected = jdbcTemplate.update(
                    "UPDATE dbo.kpi_d802_d803_lms_usage SET total_lecturers = NULL, active_lecturers = NULL, lecturer_rate = NULL, lecturer_notes = NULL, updated_at = SYSDATETIME() WHERE period_code = ?",
                    normalizedPeriod
            );
        }
        jdbcTemplate.update(
                "DELETE FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ? AND total_lecturers IS NULL AND total_students IS NULL",
                normalizedPeriod
        );
        return affected;
    }

    private void ensureLegacySeededD802(String activeKpi, String periodCode) {
        if (batchLedgerService == null) return;
        boolean isD803 = "D8.03".equals(activeKpi);
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, semester, school_year, total_lecturers, active_lecturers, lecturer_rate, lecturer_notes, " +
                "total_students, active_students, student_rate, student_notes, source_mode, file_name, uploaded_by, batch_id " +
                "FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            Object totObj = isD803 ? r.get("total_students") : r.get("total_lecturers");
            if (totObj == null) return;
            int tot = ((Number) totObj).intValue();
            int act = (isD803 ? r.get("active_students") : r.get("active_lecturers")) instanceof Number
                ? ((Number) (isD803 ? r.get("active_students") : r.get("active_lecturers"))).intValue() : 0;
            double rate = (isD803 ? r.get("student_rate") : r.get("lecturer_rate")) instanceof Number
                ? ((Number) (isD803 ? r.get("student_rate") : r.get("lecturer_rate"))).doubleValue() : 0.0;
            String label = Objects.toString(r.get("semester"), "") + " (" + Objects.toString(r.get("school_year"), "") + ")";
            batchLedgerService.ensureLegacyRosterSeeded(activeKpi, periodCode, label.trim(),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_" + activeKpi + "_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) act, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(isD803 ? r.get("student_notes") : r.get("lecturer_notes"), null),
                r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededD802 notice: {}", e.getMessage()); }
    }

    private void recomputeD802FromActiveBatches(String activeKpi, String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        boolean isD803 = "D8.03".equals(activeKpi);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            clearUsageSide(periodCode, isD803);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String[] parts = extractSemesterAndYear(periodCode);
        LmsUsageRecord rec = new LmsUsageRecord();
        rec.periodCode = periodCode;
        rec.semester = parts[0];
        rec.schoolYear = parts[1];
        rec.rowOrder = 1;
        int num = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int den = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        String summaryNote = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %,d / %,d %s truy cập LMS > 1 lần/tuần (%.2f%%).",
                activeBatches.size(), num, den, isD803 ? "SV" : "GV", agg.computedValue)
            : (latest.notes != null ? latest.notes : "");
        if (isD803) {
            rec.activeStudents = num;
            rec.totalStudents = den;
            rec.studentRate = agg.computedValue;
            rec.studentNotes = summaryNote;
        } else {
            rec.activeLecturers = num;
            rec.totalLecturers = den;
            rec.lecturerRate = agg.computedValue;
            rec.lecturerNotes = summaryNote;
        }
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        upsertUsageRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId, true);
        syncRecordToKpiDataPoints(rec, activeKpi, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertUsageRecord(LmsUsageRecord rec, String sourceMode, Integer uploadedBy, boolean preserveOtherSide) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT TOP 1 id, total_lecturers, active_lecturers, lecturer_rate, lecturer_notes, " +
                "total_students, active_students, student_rate, student_notes " +
                "FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ?",
                rec.periodCode
        );

        if (!existing.isEmpty()) {
            Map<String, Object> old = existing.get(0);
            if (preserveOtherSide) {
                if (rec.totalLecturers == null && old.get("total_lecturers") != null) {
                    rec.totalLecturers = ((Number) old.get("total_lecturers")).intValue();
                    rec.activeLecturers = old.get("active_lecturers") != null ? ((Number) old.get("active_lecturers")).intValue() : null;
                    rec.lecturerRate = old.get("lecturer_rate") != null ? ((Number) old.get("lecturer_rate")).doubleValue() : null;
                    rec.lecturerNotes = Objects.toString(old.get("lecturer_notes"), "");
                }
                if (rec.totalStudents == null && old.get("total_students") != null) {
                    rec.totalStudents = ((Number) old.get("total_students")).intValue();
                    rec.activeStudents = old.get("active_students") != null ? ((Number) old.get("active_students")).intValue() : null;
                    rec.studentRate = old.get("student_rate") != null ? ((Number) old.get("student_rate")).doubleValue() : null;
                    rec.studentNotes = Objects.toString(old.get("student_notes"), "");
                }
            }
            long id = ((Number) old.get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_d802_d803_lms_usage SET " +
                "semester = ?, school_year = ?, row_order = ?, " +
                "total_lecturers = ?, active_lecturers = ?, lecturer_rate = ?, lecturer_notes = ?, " +
                "total_students = ?, active_students = ?, student_rate = ?, student_notes = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.semester);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.totalLecturers);
                    setNullableInt(ps, 5, rec.activeLecturers);
                    setNullableDecimal(ps, 6, rec.lecturerRate);
                    ps.setString(7, rec.lecturerNotes);
                    setNullableInt(ps, 8, rec.totalStudents);
                    setNullableInt(ps, 9, rec.activeStudents);
                    setNullableDecimal(ps, 10, rec.studentRate);
                    ps.setString(11, rec.studentNotes);
                    ps.setString(12, sourceMode);
                    ps.setString(13, buildCombinedNotes(rec));
                    ps.setString(14, rec.fileName);
                    setNullableInt(ps, 15, uploadedBy);
                    ps.setString(16, rec.batchId);
                    ps.setLong(17, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d802_d803_lms_usage " +
                "(period_code, semester, school_year, row_order, " +
                "total_lecturers, active_lecturers, lecturer_rate, lecturer_notes, " +
                "total_students, active_students, student_rate, student_notes, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.semester);
                    ps.setString(3, rec.schoolYear);
                    ps.setInt(4, rec.rowOrder);
                    setNullableInt(ps, 5, rec.totalLecturers);
                    setNullableInt(ps, 6, rec.activeLecturers);
                    setNullableDecimal(ps, 7, rec.lecturerRate);
                    ps.setString(8, rec.lecturerNotes);
                    setNullableInt(ps, 9, rec.totalStudents);
                    setNullableInt(ps, 10, rec.activeStudents);
                    setNullableDecimal(ps, 11, rec.studentRate);
                    ps.setString(12, rec.studentNotes);
                    ps.setString(13, sourceMode);
                    ps.setString(14, buildCombinedNotes(rec));
                    ps.setString(15, rec.fileName);
                    setNullableInt(ps, 16, uploadedBy);
                    ps.setString(17, rec.batchId);
                }
            );
        }
    }

    private String buildCombinedNotes(LmsUsageRecord rec) {
        if (rec.notes != null && !rec.notes.isBlank()) {
            return rec.notes;
        }
        List<String> parts = new ArrayList<>();
        if (rec.lecturerNotes != null && !rec.lecturerNotes.isBlank()) {
            parts.add("GV: " + rec.lecturerNotes);
        }
        if (rec.studentNotes != null && !rec.studentNotes.isBlank()) {
            parts.add("SV: " + rec.studentNotes);
        }
        return String.join(" | ", parts);
    }

    private void syncRecordToKpiDataPoints(LmsUsageRecord rec, String activeKpi, String entrySource, String fileName) {
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        if ("D8.02".equals(activeKpi) && rec.lecturerRate != null && rec.totalLecturers != null && rec.activeLecturers != null) {
            String note = String.format(
                "%s%s (%s) có %,d / %,d GV truy cập LMS > 1 lần/tuần → Tỷ lệ D8.02: %.2f%%.",
                prefix, rec.semester, rec.schoolYear, rec.activeLecturers, rec.totalLecturers, rec.lecturerRate
            );
            syncToKpiDataPoints("D8.02", rec.periodCode, rec.lecturerRate, note, entrySource);
        }
        if ("D8.03".equals(activeKpi) && rec.studentRate != null && rec.totalStudents != null && rec.activeStudents != null) {
            String note = String.format(
                "%s%s (%s) có %,d / %,d SV truy cập LMS > 1 lần/tuần → Tỷ lệ D8.03: %.2f%%.",
                prefix, rec.semester, rec.schoolYear, rec.activeStudents, rec.totalStudents, rec.studentRate
            );
            syncToKpiDataPoints("D8.03", rec.periodCode, rec.studentRate, note, entrySource);
        }
    }

    private void syncToKpiDataPoints(String kpiCode, String periodCode, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class, kpiCode
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition {} not found in dbo.kpi_definitions; skipping kpi_data_points sync.", kpiCode);
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? AND cycle_id = 6",
                    Integer.class, periodCode
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for {}.", periodCode, kpiCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiD802Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiD802Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI {} ({}) to kpi_data_points: {}", kpiCode, periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod, String activeKpi) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", activeKpi);
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, semester, school_year, row_order, " +
            "total_lecturers, active_lecturers, lecturer_rate, lecturer_notes, " +
            "total_students, active_students, student_rate, student_notes, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_d802_d803_lms_usage ORDER BY school_year ASC, semester ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        boolean isD803 = "D8.03".equals(activeKpi);
        for (Map<String, Object> row : dbRows) {
            if (isD803 && row.get("total_students") == null) continue;
            if (!isD803 && row.get("total_lecturers") == null) continue;
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("semester", Objects.toString(row.get("semester"), ""));
            jo.put("school_year", Objects.toString(row.get("school_year"), ""));
            jo.put("row_order", row.get("row_order"));

            putNullableInt(jo, "total_lecturers", row.get("total_lecturers"));
            putNullableInt(jo, "active_lecturers", row.get("active_lecturers"));
            putNullableDouble(jo, "lecturer_rate", row.get("lecturer_rate"));
            jo.put("lecturer_notes", Objects.toString(row.get("lecturer_notes"), ""));

            putNullableInt(jo, "total_students", row.get("total_students"));
            putNullableInt(jo, "active_students", row.get("active_students"));
            putNullableDouble(jo, "student_rate", row.get("student_rate"));
            jo.put("student_notes", Objects.toString(row.get("student_notes"), ""));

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
            Object d802Rate = selected.opt("lecturer_rate");
            Object d803Rate = selected.opt("student_rate");
            Object activeRate = "D8.03".equals(activeKpi) ? d803Rate : d802Rate;

            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_d802_rate", d802Rate != null ? d802Rate : JSONObject.NULL);
            res.put("active_d803_rate", d803Rate != null ? d803Rate : JSONObject.NULL);
            res.put("active_rate", activeRate != null ? activeRate : JSONObject.NULL);

            String fileSrc = selected.optString("file_name", "Excel");
            if ("D8.03".equals(activeKpi) && selected.opt("student_rate") != JSONObject.NULL) {
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: %s (%s) có %,d / %,d SV truy cập LMS > 1 lần/tuần → Tỷ lệ D8.03: %.2f%%.",
                    fileSrc, selected.getString("semester"), selected.getString("school_year"),
                    selected.optInt("active_students", 0), selected.optInt("total_students", 0),
                    selected.optDouble("student_rate", 0.0)
                ));
            } else if ("D8.02".equals(activeKpi) && selected.opt("lecturer_rate") != JSONObject.NULL) {
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: %s (%s) có %,d / %,d GV truy cập LMS > 1 lần/tuần → Tỷ lệ D8.02: %.2f%%.",
                    fileSrc, selected.getString("semester"), selected.getString("school_year"),
                    selected.optInt("active_lecturers", 0), selected.optInt("total_lecturers", 0),
                    selected.optDouble("lecturer_rate", 0.0)
                ));
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null) {
            ensureLegacySeededD802(activeKpi, targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, activeKpi, targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        return res;
    }

    private String[] extractSemesterAndYear(String periodCode) {
        String sem = normalizeSemester(periodCode);
        String sy = normalizeSchoolYear(periodCode);
        return new String[]{ sem != null ? sem : "HK1", sy != null ? sy : "2025-2026" };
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

    private static class LmsUsageRecord {
        int rowOrder;
        String periodCode;
        String semester;
        String schoolYear;
        Integer totalLecturers;
        Integer activeLecturers;
        Double lecturerRate;
        String lecturerNotes;
        Integer totalStudents;
        Integer activeStudents;
        Double studentRate;
        String studentNotes;
        String notes;
        String fileName;
        String batchId;
    }
}
