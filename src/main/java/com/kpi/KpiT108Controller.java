package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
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
 * KpiT108Controller - REST endpoints for KPI T1.08
 * - T1.08: "Tỷ lệ SV được cảnh báo học tập đúng hạn" = Số SV được cảnh báo / Tổng SV vi phạm ngưỡng × 100%
 * Chu kỳ: Học kỳ (Semester, cycle_id = 6, e.g. TERM_2025-2026_HK1)
 *
 * Strictly enforces single-cycle behavior matching the KPI card:
 * - Template download returns ONLY 1 data row stamped with the card's term/school year.
 * - Upload validates BEFORE any DB write that the Excel contains ONLY the card's term
 *   (rejecting other terms, multiple terms, extra blank cycle rows, duplicates, or invalid values).
 * - Data lookup with exact_period=true (default) returns ONLY the requested card's term.
 */
@RestController
@RequestMapping({"/api/kpi/t108", "/kpi/t108"})
public class KpiT108Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT108Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t108_canh_bao_hoc_tap.xlsx";
    private static final String[] VALID_SEMESTERS = {"HK1", "HK2", "HK3"};
    private static final Pattern SCHOOL_YEAR_PATTERN = Pattern.compile("(20\\d{2}|19\\d{2})\\s*[-_–/]\\s*(20\\d{2}|19\\d{2})");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_t108_academic_warning_data is managed via migration V52.
    }

    static String stripAccentsUpper(String raw) {
        if (raw == null) return "";
        return Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('Đ', 'D')
                .replace('đ', 'd')
                .trim()
                .replaceAll("\\s+", " ")
                .toUpperCase(Locale.ROOT);
    }

    String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = SCHOOL_YEAR_PATTERN.matcher(raw.trim());
        if (!m.find()) return null;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        if (y2 != y1 + 1) return null;
        return y1 + "-" + y2;
    }

    String normalizeSemester(String raw) {
        if (raw == null) return null;
        String ascii = stripAccentsUpper(raw);
        if (ascii.isEmpty()) return null;

        String stripped = ascii
                .replaceAll("(?:NAM(?:\\s*HOC)?\\s*)?(?:20\\d{2}|19\\d{2})\\s*[-_–/]\\s*(?:20\\d{2}|19\\d{2})", " ")
                .replaceAll("^TERM[_\\s-]*", "")
                .replaceAll("[_\\-]+", " ")
                .trim()
                .replaceAll("\\s+", " ");

        if (stripped.isEmpty()) return null;

        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:3|III|HE|SUMMER)$")) {
            return "HK3";
        }
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:2|II)$")) {
            return "HK2";
        }
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:1|I)$")) {
            return "HK1";
        }
        return null;
    }

    String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String clean = period.trim().toUpperCase(Locale.ROOT);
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
        if (fallbackPeriodCode != null && !fallbackPeriodCode.trim().isEmpty()) {
            return fallbackPeriodCode.trim();
        }
        return null;
    }

    String[] resolveDefaultPtitTermAndYear() {
        LocalDate now = LocalDate.now();
        int year = now.getYear();
        int month = now.getMonthValue();
        String schoolYear = month >= 9 ? (year + "-" + (year + 1)) : ((year - 1) + "-" + year);
        String term;
        if (month >= 2 && month <= 6) {
            term = "HK2";
        } else if (month == 7 || month == 8) {
            term = "HK3";
        } else {
            term = "HK1";
        }
        return new String[]{term, schoolYear};
    }

    private String[] resolveTargetTermAndYear(String period) {
        String[] defaults = resolveDefaultPtitTermAndYear();
        if (period == null || period.trim().isEmpty()) {
            return defaults;
        }
        String term = normalizeSemester(period);
        String sy = normalizeSchoolYear(period);
        return new String[]{
                term != null ? term : defaults[0],
                sy != null ? sy : defaults[1]
        };
    }

    private boolean isGuideSheet(String name) {
        if (name == null) return false;
        String ascii = stripAccentsUpper(name);
        return ascii.contains("HUONG DAN") || ascii.contains("HUONGDAN") || ascii.contains("GUIDE");
    }

    private Sheet findDataSheet(Workbook wb) {
        if (wb == null || wb.getNumberOfSheets() == 0) return null;
        // 1. Prefer sheets explicitly matching T1.08 / Cảnh báo / Nhập liệu
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i);
            if (isGuideSheet(name)) continue;
            String ascii = stripAccentsUpper(name);
            if (ascii.contains("T1.08") || ascii.contains("T108") || ascii.contains("CANH BAO") || ascii.contains("NHAP LIEU")) {
                return wb.getSheetAt(i);
            }
        }
        // 2. Fallback to first non-guide sheet
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i);
            if (!isGuideSheet(name)) {
                return wb.getSheetAt(i);
            }
        }
        return wb.getSheetAt(0);
    }

    private boolean isFooterText(String text) {
        String ascii = stripAccentsUpper(text);
        return ascii.startsWith("GHI CHU")
                || ascii.startsWith("LUU Y")
                || ascii.startsWith("HUONG DAN")
                || ascii.startsWith("TONG");
    }

    private int findHeaderRowIndex(Sheet sheet, FormulaEvaluator evaluator) {
        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int lastCell = Math.max(row.getLastCellNum(), 0);
            for (int c = 0; c < lastCell; c++) {
                String ascii = stripAccentsUpper(getCellString(row.getCell(c), evaluator));
                if (ascii.contains("HOC KY") || ascii.contains("HOC KI") || ascii.contains("NAM HOC")) {
                    return r;
                }
            }
        }
        return 3; // Standard Row 4 (0-based 3)
    }

    private byte[] adaptTemplateToSingleTerm(byte[] rawBytes, String targetTerm, String targetSchoolYear) throws Exception {
        try (InputStream is = new ByteArrayInputStream(rawBytes);
             Workbook workbook = WorkbookFactory.create(is);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet sheet = findDataSheet(workbook);
            if (sheet != null) {
                int headerRowIdx = findHeaderRowIndex(sheet, evaluator);
                int colStt = -1;
                int colSemester = 0;
                int colYear = 1;
                int colViolating = 2;
                int colWarned = 3;

                Row headerRow = sheet.getRow(headerRowIdx);
                if (headerRow != null) {
                    int lastCell = Math.max(headerRow.getLastCellNum(), 0);
                    for (int c = 0; c < lastCell; c++) {
                        String val = stripAccentsUpper(getCellString(headerRow.getCell(c), evaluator));
                        if (val.contains("STT")) colStt = c;
                        else if (val.contains("HOC KY") || val.contains("HOC KI")) colSemester = c;
                        else if (val.contains("NAM HOC")) colYear = c;
                        else if (val.contains("VI PHAM") || val.contains("NGUONG")) colViolating = c;
                        else if ((val.contains("DUOC CANH BAO") || val.contains("CANH BAO DUNG HAN")) && !val.contains("TY LE") && !val.contains("%")) colWarned = c;
                    }
                }

                int firstDataRowIdx = headerRowIdx + 1;
                Row dataRow = sheet.getRow(firstDataRowIdx);
                if (dataRow == null) {
                    dataRow = sheet.createRow(firstDataRowIdx);
                }

                if (colStt >= 0 && colStt != colSemester && colStt != colYear) {
                    Cell sttCell = dataRow.getCell(colStt) != null ? dataRow.getCell(colStt) : dataRow.createCell(colStt);
                    KpiTemplateProfileHelper.setCellNumericSafely(sttCell, 1);
                }

                Cell semCell = dataRow.getCell(colSemester) != null ? dataRow.getCell(colSemester) : dataRow.createCell(colSemester);
                KpiTemplateProfileHelper.setCellStringSafely(semCell, targetTerm);

                Cell yearCell = dataRow.getCell(colYear) != null ? dataRow.getCell(colYear) : dataRow.createCell(colYear);
                KpiTemplateProfileHelper.setCellStringSafely(yearCell, targetSchoolYear);

                Cell violatingCell = dataRow.getCell(colViolating);
                KpiTemplateProfileHelper.setCellBlankSafely(violatingCell);

                Cell warnedCell = dataRow.getCell(colWarned);
                KpiTemplateProfileHelper.setCellBlankSafely(warnedCell);

                // Remove any merged regions located below firstDataRowIdx
                for (int i = sheet.getNumMergedRegions() - 1; i >= 0; i--) {
                    CellRangeAddress region = sheet.getMergedRegion(i);
                    if (region.getFirstRow() > firstDataRowIdx) {
                        sheet.removeMergedRegion(i);
                    }
                }

                // Strictly remove all rows below firstDataRowIdx
                for (int r = sheet.getLastRowNum(); r > firstDataRowIdx; r--) {
                    Row extra = sheet.getRow(r);
                    if (extra != null) {
                        sheet.removeRow(extra);
                    }
                }
            }

            workbook.write(out);
            return out.toByteArray();
        }
    }

    private byte[] buildFallbackWorkbook(String targetTerm, String targetSchoolYear) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Nhập liệu T1.08");
            ws.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            ws.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            ws.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            ws.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI T1.08 — TỶ LỆ SINH VIÊN ĐƯỢC CẢNH BÁO HỌC TẬP ĐÚNG HẠN");

            Row hdr = ws.createRow(3);
            String[] headers = {
                    "Học kỳ", "Năm học",
                    "Tổng SV vi phạm ngưỡng\n(người)",
                    "Số SV được cảnh báo đúng hạn\n(người)"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            Row row = ws.createRow(4);
            row.createCell(0).setCellValue(targetTerm);
            row.createCell(1).setCellValue(targetSchoolYear);
            row.createCell(2);
            row.createCell(3);

            DataValidationHelper dvHelper = ws.getDataValidationHelper();
            DataValidationConstraint semConstraint = dvHelper.createExplicitListConstraint(VALID_SEMESTERS);
            CellRangeAddressList semRange = new CellRangeAddressList(4, 4, 0, 0);
            DataValidation semValidation = dvHelper.createValidation(semConstraint, semRange);
            semValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            semValidation.setShowErrorBox(true);
            semValidation.createErrorBox("Học kỳ không hợp lệ", "Vui lòng chọn đúng Học kỳ trong danh sách: HK1, HK2 hoặc HK3.");
            ws.addValidationData(semValidation);

            Sheet guide = wb.createSheet("Huongdan");
            guide.setColumnWidth(0, 22000);
            String[] guideLines = {
                    "HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG",
                    "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.08",
                    "Quy tắc kỳ báo cáo: Mỗi tệp Excel chỉ được khai báo duy nhất 1 dòng dữ liệu khớp với học kỳ đang chọn trên thẻ KPI.",
                    "Hệ thống sẽ từ chối tải lên nếu tệp chứa học kỳ khác, nhiều học kỳ, dòng thừa của học kỳ khác hoặc dữ liệu trùng lặp."
            };
            for (int i = 0; i < guideLines.length; i++) {
                guide.createRow(i).createCell(0).setCellValue(guideLines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t108/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "period", required = false) String period) {
        try {
            String[] target = resolveTargetTermAndYear(period);
            String targetTerm = target[0];
            String targetSchoolYear = target[1];

            byte[] rawBytes = null;
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    rawBytes = Files.readAllBytes(Paths.get(p));
                    break;
                }
            }

            byte[] outputBytes = rawBytes != null
                    ? adaptTemplateToSingleTerm(rawBytes, targetTerm, targetSchoolYear)
                    : buildFallbackWorkbook(targetTerm, targetSchoolYear);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(outputBytes.length);
            return ResponseEntity.ok().headers(headers).body(outputBytes);
        } catch (Exception e) {
            log.error("Error downloading T1.08 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t108/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadAcademicWarningData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "period_code", required = false) String periodCodeParam,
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

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String lowerName = originalFilename.toLowerCase(Locale.ROOT);
        if (!lowerName.endsWith(".xlsx") && !lowerName.endsWith(".xls")) {
            result.put("status", "ERROR");
            result.put("message", "Chỉ hỗ trợ định dạng tệp Excel (.xlsx hoặc .xls).");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String effectivePeriodParam = (period != null && !period.isBlank()) ? period : periodCodeParam;

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Không thể đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes);
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet sheet = findDataSheet(workbook);

            if (sheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Locate header row (contains "Học kỳ" or "Năm học")
            int headerRowIdx = findHeaderRowIndex(sheet, evaluator);
            int colStt = -1;
            int colSemester = 0;
            int colYear = 1;
            int colViolating = 2;
            int colWarned = 3;
            int colDeadline = -1;
            int colNotes = -1;

            Row hdrRow = sheet.getRow(headerRowIdx);
            if (hdrRow != null) {
                int lastCell = Math.max(hdrRow.getLastCellNum(), 0);
                for (int c = 0; c < lastCell; c++) {
                    String val = stripAccentsUpper(getCellString(hdrRow.getCell(c), evaluator));
                    if (val.contains("STT")) colStt = c;
                    else if (val.contains("HOC KY") || val.contains("HOC KI")) colSemester = c;
                    else if (val.contains("NAM HOC")) colYear = c;
                    else if (val.contains("VI PHAM") || val.contains("NGUONG")) colViolating = c;
                    else if ((val.contains("DUOC CANH BAO") || val.contains("CANH BAO DUNG HAN")) && !val.contains("TY LE") && !val.contains("%")) colWarned = c;
                    else if (val.contains("DOT") || val.contains("NGAY BAN HANH")) colDeadline = c;
                    else if (val.contains("GHI CHU") || val.contains("MINH CHUNG")) colNotes = c;
                }
            }

            Set<String> allDeclaredPeriods = new LinkedHashSet<>();
            Map<String, WarningRow> parsedByPeriod = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();
            String batchId = UUID.randomUUID().toString();

            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                int excelRowNum = r + 1;
                String sttRaw = colStt >= 0 ? getCellString(row.getCell(colStt), evaluator) : "";
                String semRaw = getCellString(row.getCell(colSemester), evaluator);
                String yearRaw = getCellString(row.getCell(colYear), evaluator);

                if (isFooterText(sttRaw) || isFooterText(semRaw)) {
                    break;
                }

                String violatingStr = getCellString(row.getCell(colViolating), evaluator);
                String warnedStr = getCellString(row.getCell(colWarned), evaluator);

                // Skip completely blank rows
                if (semRaw.isEmpty() && yearRaw.isEmpty() && violatingStr.isEmpty() && warnedStr.isEmpty()) {
                    continue;
                }

                boolean hasNumericInput = !violatingStr.isEmpty() || !warnedStr.isEmpty();
                String semester = normalizeSemester(semRaw);
                String schoolYear = normalizeSchoolYear(yearRaw);

                if (semester == null || schoolYear == null) {
                    if (semester == null) {
                        validationErrors.add("Dòng " + excelRowNum + ": Học kỳ \"" + (semRaw.isEmpty() ? "(trống)" : semRaw)
                                + "\" không hợp lệ (chỉ chấp nhận HK1, HK2 hoặc HK3).");
                    }
                    if (schoolYear == null) {
                        validationErrors.add("Dòng " + excelRowNum + ": Năm học \"" + (yearRaw.isEmpty() ? "(trống)" : yearRaw)
                                + "\" không hợp lệ (định dạng chuẩn YYYY-YYYY, ví dụ: 2025-2026).");
                    }
                    continue;
                }

                String periodCode = "TERM_" + schoolYear + "_" + semester;
                allDeclaredPeriods.add(periodCode);

                // Extra blank rows with a valid cycle are still recorded in allDeclaredPeriods
                // so Policy 1A rejects files containing other school terms.
                if (!hasNumericInput) {
                    continue;
                }

                if (parsedByPeriod.containsKey(periodCode)) {
                    validationErrors.add("Dòng " + excelRowNum + ": Học kỳ " + semester + " (" + schoolYear
                            + ") bị trùng lặp trong tệp Excel.");
                    continue;
                }

                Integer violatingVal = parseNonNegativeInt(row.getCell(colViolating), evaluator);
                Integer warnedVal = parseNonNegativeInt(row.getCell(colWarned), evaluator);
                Integer sttVal = colStt >= 0 ? parseNonNegativeInt(row.getCell(colStt), evaluator) : null;
                String deadlineNote = colDeadline >= 0 ? getCellString(row.getCell(colDeadline), evaluator) : "";
                String notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

                if (violatingVal == null || warnedVal == null) {
                    validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                            + "): Số liệu SV vi phạm ngưỡng hoặc SV được cảnh báo phải là số nguyên không âm.");
                    continue;
                }
                if (warnedVal > violatingVal) {
                    validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                            + "): Số SV được cảnh báo (" + warnedVal + ") không được vượt quá Tổng SV vi phạm ngưỡng (" + violatingVal + ").");
                    continue;
                }

                double warningRate = violatingVal == 0
                        ? 100.0
                        : Math.round(((double) warnedVal / violatingVal) * 10000.0) / 100.0;

                WarningRow wr = new WarningRow();
                wr.rowOrder = sttVal != null ? sttVal : (parsedByPeriod.size() + 1);
                wr.semester = semester;
                wr.schoolYear = schoolYear;
                wr.periodCode = periodCode;
                wr.thresholdViolatingStudents = violatingVal;
                wr.warnedStudents = warnedVal;
                wr.warningRate = warningRate;
                wr.warningDeadlineNote = deadlineNote;
                wr.validationStatus = "OK";
                wr.notes = notes;
                wr.fileName = originalFilename;
                wr.batchId = batchId;
                parsedByPeriod.put(periodCode, wr);
            }

            // Validation order strictly BEFORE any database write:
            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(effectivePeriodParam, allDeclaredPeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedByPeriod.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            List<WarningRow> parsedRows = new ArrayList<>(parsedByPeriod.values());

            if (batchLedgerService != null && parsedRows.size() == 1) {
                WarningRow wr = parsedRows.get(0);
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "T1.08";
                incoming.periodCode = wr.periodCode;
                incoming.reportPeriodLabel = wr.semester + " (" + wr.schoolYear + ")";
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) wr.warnedStudents;
                incoming.denominator = (double) wr.thresholdViolatingStudents;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = wr.warningRate;
                incoming.rowCount = 1;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.notes = wr.notes;
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%",
                    () -> ensureLegacySeededT108(wr.periodCode),
                    committed -> recomputeT108FromActiveBatches(wr.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(wr.periodCode, true)
                );
            }

            for (WarningRow wr : parsedRows) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_t108_academic_warning_data WHERE period_code = ?", wr.periodCode);
            }

            String insertSql = "INSERT INTO dbo.kpi_t108_academic_warning_data " +
                    "(period_code, semester, school_year, row_order, threshold_violating_students, warned_students, " +
                    "warning_rate, warning_deadline_note, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    WarningRow wr = parsedRows.get(i);
                    ps.setString(1, wr.periodCode);
                    ps.setString(2, wr.semester);
                    ps.setString(3, wr.schoolYear);
                    ps.setInt(4, wr.rowOrder);
                    ps.setInt(5, wr.thresholdViolatingStudents);
                    ps.setInt(6, wr.warnedStudents);
                    ps.setBigDecimal(7, BigDecimal.valueOf(wr.warningRate));
                    ps.setString(8, wr.warningDeadlineNote);
                    ps.setString(9, wr.validationStatus);
                    ps.setString(10, wr.notes);
                    ps.setString(11, wr.fileName);
                    if (uploadedBy != null) ps.setInt(12, uploadedBy);
                    else ps.setNull(12, Types.INTEGER);
                    ps.setString(13, wr.batchId);
                }

                @Override
                public int getBatchSize() {
                    return parsedRows.size();
                }
            });

            // Sync uploaded semester to kpi_data_points
            for (WarningRow wr : parsedRows) {
                String t108Note = String.format(
                    "[Từ tệp \"%s\"]: %s (%s) có %,d / %,d SV vi phạm ngưỡng được cảnh báo đúng hạn → Tỷ lệ T1.08: %.2f%%.",
                    originalFilename, wr.semester, wr.schoolYear, wr.warnedStudents, wr.thresholdViolatingStudents, wr.warningRate
                );
                syncToKpiDataPoints(wr.periodCode, wr.warningRate, t108Note);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            String targetPeriod = normalizePeriod(effectivePeriodParam, parsedRows.get(parsedRows.size() - 1).periodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod, true);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.08 thành công (" + parsedRows.size() + " học kỳ).");
            responsePayload.put("uploaded_count", parsedRows.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());

        } catch (Exception e) {
            log.error("Error processing T1.08 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/t108/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getAcademicWarningData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false, defaultValue = "true") boolean exactPeriod) {
        try {
            String targetPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(targetPeriod, exactPeriod && targetPeriod != null);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching T1.08 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteAcademicWarningData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        String p = normalizePeriod(period, null);
        if (batchLedgerService != null && p != null) {
            return batchLedgerService.executeDeleteAllBatches(
                "T1.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                () -> ensureLegacySeededT108(p),
                () -> {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_t108_academic_warning_data WHERE period_code = ?", p);
                    if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
                },
                () -> buildDataResponse(p, true)
            );
        }
        int deleted = p != null ? jdbcTemplate.update("DELETE FROM dbo.kpi_t108_academic_warning_data WHERE period_code = ?", p) : 0;
        return ResponseEntity.ok(new JSONObject().put("status", "SUCCESS").put("deleted", deleted).toString());
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchT108(
            @PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch(
            "T1.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededT108(p),
            outcome -> recomputeT108FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildDataResponse(p, true)
        );
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchT108(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("T1.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p, true));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchT108(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch(
            "T1.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeT108FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildDataResponse(p, true)
        );
    }

    private void ensureLegacySeededT108(String periodCode) {
        if (batchLedgerService == null || periodCode == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, semester, school_year, threshold_violating_students, warned_students, warning_rate, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_t108_academic_warning_data WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int viol = r.get("threshold_violating_students") instanceof Number ? ((Number) r.get("threshold_violating_students")).intValue() : 0;
            int warn = r.get("warned_students") instanceof Number ? ((Number) r.get("warned_students")).intValue() : 0;
            double rate = r.get("warning_rate") instanceof Number ? ((Number) r.get("warning_rate")).doubleValue() : 0.0;
            String label = Objects.toString(r.get("semester"), "HK1") + " (" + Objects.toString(r.get("school_year"), "") + ")";
            batchLedgerService.ensureLegacyRosterSeeded(
                "T1.08", periodCode, label, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                Objects.toString(r.get("batch_id"), "LEGACY_T108_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) warn, (double) viol, rate, 1,
                "EXCEL_UPLOAD", Objects.toString(r.get("file_name"), null), Objects.toString(r.get("notes"), null),
                r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) { log.debug("ensureLegacySeededT108 notice: {}", e.getMessage()); }
    }

    private void recomputeT108FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_t108_academic_warning_data WHERE period_code = ?", periodCode);
        if (activeBatches == null || activeBatches.isEmpty()) {
            if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
            return;
        }
        int warned = agg != null && agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int violating = agg != null && agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        double rate = violating == 0 ? 100.0 : (agg != null && agg.computedValue != null ? agg.computedValue : Math.round(((double) warned / violating) * 10000.0) / 100.0);
        String[] target = resolveTargetTermAndYear(periodCode);
        String sem = target[0];
        String sy = target[1];
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %s (%s) có %,d / %,d SV vi phạm ngưỡng được cảnh báo đúng hạn → Tỷ lệ T1.08: %.2f%%.",
                activeBatches.size(), sem, sy, warned, violating, rate)
            : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_t108_academic_warning_data " +
            "(period_code, semester, school_year, row_order, threshold_violating_students, warned_students, warning_rate, warning_deadline_note, validation_status, notes, file_name, uploaded_by, batch_id) " +
            "VALUES (?, ?, ?, 1, ?, ?, ?, N'', N'OK', ?, ?, ?, ?)",
            periodCode, sem, sy, violating, warned, BigDecimal.valueOf(rate), note, fileSummary, actorId, latest.batchId
        );
        syncToKpiDataPoints(periodCode, rate, activeBatches.size() > 1 ? note : String.format("[Từ tệp \"%s\"]: %s (%s) có %,d / %,d SV vi phạm ngưỡng được cảnh báo đúng hạn → Tỷ lệ T1.08: %.2f%%.", fileSummary, sem, sy, warned, violating, rate));
        if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
    }

    private JSONObject buildDataResponse(String targetPeriod, boolean exactOnly) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.08");
        res.put("active_period", targetPeriod != null ? targetPeriod : JSONObject.NULL);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, semester, school_year, row_order, threshold_violating_students, warned_students, " +
            "warning_rate, warning_deadline_note, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_t108_academic_warning_data ORDER BY school_year ASC, semester ASC"
        );

        String targetCanonical = targetPeriod != null ? KpiPeriodValidationHelper.canonicalKey(targetPeriod) : "";

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        for (Map<String, Object> row : dbRows) {
            String pCode = Objects.toString(row.get("period_code"), "");
            String sem = Objects.toString(row.get("semester"), "");
            String sy = Objects.toString(row.get("school_year"), "");
            boolean isMatch = targetPeriod != null && (
                    pCode.equalsIgnoreCase(targetPeriod)
                    || (!targetCanonical.isEmpty() && targetCanonical.equals(KpiPeriodValidationHelper.canonicalKey(pCode)))
            );

            if (exactOnly && !isMatch) {
                continue;
            }

            JSONObject jo = new JSONObject();
            int violating = row.get("threshold_violating_students") != null ? ((Number) row.get("threshold_violating_students")).intValue() : 0;
            int warned = row.get("warned_students") != null ? ((Number) row.get("warned_students")).intValue() : 0;
            double rate = row.get("warning_rate") != null ? ((Number) row.get("warning_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("semester", sem);
            jo.put("school_year", sy);
            jo.put("row_order", row.get("row_order"));
            jo.put("threshold_violating_students", violating);
            jo.put("warned_students", warned);
            jo.put("warning_rate", rate);
            jo.put("warning_deadline_note", Objects.toString(row.get("warning_deadline_note"), ""));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (isMatch) {
                activeRow = jo;
            }
            latestRow = jo;
            latestFileName = jo.optString("file_name", null);
            latestUploadedAt = jo.optString("uploaded_at", null);
            latestBatchId = jo.optString("batch_id", null);
        }

        JSONObject selected = activeRow != null ? activeRow : (exactOnly ? null : latestRow);
        res.put("rows", rowsArr);
        if (selected != null) {
            double activeRate = selected.getDouble("warning_rate");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_rate", activeRate);
            res.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: %s (%s) có %,d / %,d SV vi phạm ngưỡng được cảnh báo đúng hạn → Tỷ lệ T1.08: %.2f%%.",
                selected.optString("file_name", "Excel"),
                selected.getString("semester"),
                selected.getString("school_year"),
                selected.getInt("warned_students"),
                selected.getInt("threshold_violating_students"),
                activeRate
            ));
            String selectedFileName = selected.optString("file_name", "");
            String selectedUploadedAt = selected.optString("uploaded_at", "");
            String selectedBatchId = selected.optString("batch_id", "");
            if (!selectedFileName.isEmpty()) res.put("file_name", selectedFileName);
            if (!selectedUploadedAt.isEmpty()) res.put("uploaded_at", selectedUploadedAt);
            if (!selectedBatchId.isEmpty()) res.put("batch_id", selectedBatchId);
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_period_code", targetPeriod != null ? targetPeriod : JSONObject.NULL);
            res.put("active_rate", JSONObject.NULL);
            if (!exactOnly) {
                if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
                if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
                if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);
            }
        }

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededT108(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "T1.08", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        return res;
    }

    private void syncToKpiDataPoints(String periodCode, double actualValue, String notes) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.08' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.08 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for T1.08.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = 'EXCEL_UPLOAD', updated_by_system = 'KpiT108Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, 'EXCEL_UPLOAD', 'KpiT108Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.08 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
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
                    if (d == Math.floor(d)) yield String.valueOf((long) d);
                    yield String.valueOf(d);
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
                if (d < 0 || d != Math.floor(d)) return null;
                return (int) d;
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

    private static class WarningRow {
        int rowOrder;
        String periodCode;
        String semester;
        String schoolYear;
        int thresholdViolatingStudents;
        int warnedStudents;
        double warningRate;
        String warningDeadlineNote;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }
}
