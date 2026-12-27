package com.kpi;

import jakarta.annotation.PostConstruct;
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
import java.nio.file.Files;
import java.nio.file.Paths;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiD801Controller - REST endpoints for KPI D8.01
 * "Tỷ lệ học phần được quản lý trên LMS"
 * Công thức: (Số học phần có LMS / Tổng học phần) × 100%
 * Template: mau_d801_hoc_phan_lms.xlsx (sheets: "D8.01 - Hoc phan LMS", "Huongdan")
 * Chu kỳ: Học kỳ (Semester, cycle_id = 6, e.g. TERM_2025-2026_HK1)
 */
@RestController
@RequestMapping({ "/api/kpi/d801", "/kpi/d801" })
@CrossOrigin(origins = "*")
public class KpiD801Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiD801Controller.class);
    private static final String D801_TEMPLATE_FILENAME = "mau_d801_hoc_phan_lms.xlsx";
    private static final String[] VALID_SEMESTERS = { "HK1", "HK2", "HK3" };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_d801_lms_courses and dbo.kpi_d801_lms_summary are managed via migration V36.
    }

    /**
     * Strip Vietnamese diacritics and normalize whitespace for resilient matching.
     */
    private static String stripAccentsUpper(String raw) {
        if (raw == null) return "";
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('Đ', 'D')
                .replace('đ', 'd');
        return normalized.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    /**
     * Normalize school year into strict "YYYY-YYYY" where second year = first year + 1.
     */
    String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(20\\d{2}|19\\d{2})\\s*[-_–/]\\s*(20\\d{2}|19\\d{2})").matcher(raw.trim());
        if (!m.find()) return null;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        if (y2 != y1 + 1) return null;
        return y1 + "-" + y2;
    }

    /**
     * Normalize semester into strict "HK1", "HK2", or "HK3".
     * Accepts common Vietnamese/English variants (e.g. "HK1", "1", "Học kỳ 1", "Học kì I",
     * "Kỳ 2", "SEMESTER_2", "Học kỳ hè", "Summer") and rejects unrecognized text by returning null.
     */
    String normalizeSemester(String raw) {
        if (raw == null) return null;
        String ascii = stripAccentsUpper(raw);
        if (ascii.isEmpty()) return null;

        // Remove any embedded school year (e.g. "2025-2026", "NAM 2025-2026", or "NAM HOC 2025-2026") before matching semester token
        String stripped = ascii
                .replaceAll("(?:NAM(?:\\s*HOC)?\\s*)?(?:20\\d{2}|19\\d{2})\\s*[-_–/]\\s*(?:20\\d{2}|19\\d{2})", " ")
                .replaceAll("^TERM[_\\s-]*", "")
                .replaceAll("[_\\-]+", " ")
                .trim()
                .replaceAll("\\s+", " ");

        if (stripped.isEmpty()) return null;

        // Explicit HK3 / Summer variants
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:3|III|HE|SUMMER)$")) {
            return "HK3";
        }
        // Explicit HK2 variants
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:2|II)$")) {
            return "HK2";
        }
        // Explicit HK1 variants
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:1|I)$")) {
            return "HK1";
        }

        return null;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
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
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
        }
        return "TERM_2025-2026_HK1";
    }

    private String[] extractSemesterAndYear(String periodCode) {
        String sem = normalizeSemester(periodCode);
        String sy = normalizeSchoolYear(periodCode);
        return new String[] { sem != null ? sem : "HK1", sy != null ? sy : "2025-2026" };
    }

    private String toLegacySemesterCode(String termPeriodCode) {
        String[] parts = extractSemesterAndYear(termPeriodCode);
        String semNum = parts[0].replace("HK", "");
        return "SEMESTER_" + semNum + "_" + parts[1];
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/d801/template
    //    Download D8.01 Excel template ("D8.01 - Hoc phan LMS" + "Huongdan")
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                    "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + D801_TEMPLATE_FILENAME,
                    "public/templates/" + D801_TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    return buildXlsxDownloadResponse(data, D801_TEMPLATE_FILENAME);
                }
            }
            byte[] fallback = buildFallbackWorkbook();
            return buildXlsxDownloadResponse(fallback, D801_TEMPLATE_FILENAME);
        } catch (Exception e) {
            log.error("Error generating D8.01 template", e);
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

    private byte[] buildFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[][] semesters = {
                    { "1", "HK1", "2024-2025" }, { "2", "HK2", "2024-2025" },
                    { "3", "HK1", "2025-2026" }, { "4", "HK2", "2025-2026" }, { "5", "HK3", "2025-2026" },
                    { "6", "HK1", "2026-2027" }, { "7", "HK2", "2026-2027" }, { "8", "HK3", "2026-2027" }
            };

            XSSFSheet sheet = wb.createSheet("D8.01 - Hoc phan LMS");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI D8.01 — TỶ LỆ HỌC PHẦN ĐƯỢC QUẢN LÝ TRÊN LMS");

            Row hdr = sheet.createRow(3);
            String[] headers = {
                    "Học kỳ", "Năm học",
                    "Số học phần có LMS", "Tổng học phần"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            for (int i = 0; i < semesters.length; i++) {
                int rIdx = 4 + i;
                Row r = sheet.createRow(rIdx);
                r.createCell(0).setCellValue(semesters[i][1]);
                r.createCell(1).setCellValue(semesters[i][2]);
            }

            // Strict dropdown validation on Học kỳ column (Col A, rows 5..12)
            DataValidationHelper dvHelper = sheet.getDataValidationHelper();
            DataValidationConstraint semConstraint = dvHelper.createExplicitListConstraint(VALID_SEMESTERS);
            CellRangeAddressList semRange = new CellRangeAddressList(4, 4 + semesters.length - 1, 0, 0);
            DataValidation semValidation = dvHelper.createValidation(semConstraint, semRange);
            semValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            semValidation.setShowErrorBox(true);
            semValidation.createErrorBox("Học kỳ không hợp lệ", "Vui lòng chọn đúng Học kỳ trong danh sách: HK1, HK2 hoặc HK3.");
            semValidation.setShowPromptBox(true);
            semValidation.createPromptBox("Chọn Học kỳ", "Chỉ chọn HK1, HK2 hoặc HK3.");
            sheet.addValidationData(semValidation);

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                    "HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG",
                    "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.01 — TỶ LỆ HỌC PHẦN ĐƯỢC QUẢN LÝ TRÊN LMS",
                    "1. Nhập Số học phần có LMS và Tổng học phần theo Học kỳ (HK1, HK2, HK3) và Năm học (YYYY-YYYY) tại sheet 'D8.01 - Hoc phan LMS'.",
                    "2. Mỗi tệp Excel chỉ được khai báo dữ liệu cho đúng 1 học kỳ khớp với kỳ đang chọn trên thẻ KPI.",
                    "3. Công thức: D8.01 (%) = (Số học phần có LMS / Tổng học phần) × 100%."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/d801/upload
    //    Parse uploaded summary Excel (Học kỳ, Năm học, Số học phần có LMS, Tổng học phần),
    //    enforce Học kỳ + Policy 1A validation, persist to dbo.kpi_d801_lms_summary & sync KPI.
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadLmsSummaryExcel(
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
            result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String effectivePeriodParam = (period != null && !period.isBlank()) ? period : periodCodeParam;
        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : D801_TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();

        Map<String, LmsSummaryRecord> parsedMap = new LinkedHashMap<>();
        List<String> validationErrors = new ArrayList<>();

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Không thể đọc dữ liệu tệp Excel D8.01: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes);
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet targetSheet = findTargetSheet(workbook);
            if (targetSheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI D8.01. Vui lòng sử dụng tệp mẫu KPI D8.01.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            parseSummarySheet(targetSheet, evaluator, parsedMap, validationErrors);

        } catch (Exception e) {
            log.error("Error reading D8.01 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel D8.01: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (!validationErrors.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", String.join(" ", validationErrors));
            result.put("errors", new JSONArray(validationErrors));
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (parsedMap.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI D8.01. Vui lòng nhập Số học phần có LMS và Tổng học phần.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        // Policy 1A: strict single-cycle match against the KPI card's selected period
        String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(effectivePeriodParam, parsedMap.keySet());
        if (periodMismatchErr != null) {
            result.put("status", "ERROR");
            result.put("message", periodMismatchErr);
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (batchLedgerService != null && parsedMap.size() == 1) {
            LmsSummaryRecord singleRec = parsedMap.values().iterator().next();
            return handleMultiBatchUploadD801(
                singleRec, fileBytes, originalFilename, uploadedBy, uploadedByName,
                KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                batchLabel, sourceOrgId, sourceOrgName, sharedDenominator, dryRun, confirmWarnings
            );
        }

        try {
            String lastPeriodCode = null;
            for (LmsSummaryRecord rec : parsedMap.values()) {
                String calcNote = buildCalcNote(rec, originalFilename);
                upsertSummaryRecord(rec, "EXCEL_UPLOAD", calcNote, uploadedBy);
                syncToKpiDataPoints(rec.periodCode, rec.ratio, calcNote, "EXCEL_UPLOAD");
                lastPeriodCode = rec.periodCode;
            }

            invalidateKpiCache();

            String targetPeriod = normalizePeriod(effectivePeriodParam, lastPeriodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI D8.01 thành công (" + parsedMap.size() + " học kỳ).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error persisting D8.01 upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu KPI D8.01: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    private Sheet findTargetSheet(Workbook wb) {
        String[] preferredKeywords = { "d8.01", "d801", "hoc phan lms", "học phần lms" };
        String[] otherKpiKeywords = { "d8.02", "d802", "d8.03", "d803", "giang vien", "giảng viên", "sinh vien", "sinh viên" };

        // 1. Prefer exact keyword match for D8.01
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase(Locale.ROOT);
            if (isGuideSheet(name)) continue;
            for (String kw : preferredKeywords) {
                if (name.contains(kw)) {
                    return wb.getSheetAt(i);
                }
            }
        }
        // 2. Fallback to first non-guide sheet that doesn't explicitly belong to D8.02/D8.03
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase(Locale.ROOT);
            if (isGuideSheet(name)) continue;
            boolean belongsToOther = false;
            for (String kw : otherKpiKeywords) {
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

    private boolean isGuideSheet(String lowerName) {
        return lowerName.contains("huong dan") || lowerName.contains("hướng dẫn") || lowerName.contains("huongdan");
    }

    private void parseSummarySheet(Sheet sheet, FormulaEvaluator evaluator,
                                   Map<String, LmsSummaryRecord> parsedMap,
                                   List<String> validationErrors) {
        int headerRowIdx = -1;
        int colStt = 0;
        int colSem = 1;
        int colYear = -1;
        int colLms = 3;
        int colTotal = 4;
        int colNotes = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean foundSem = false;
            boolean foundNumericHeader = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String val = stripAccentsUpper(getCellString(row.getCell(c), evaluator));
                if (val.contains("HOC KY") || val.contains("HOC KI") || val.equals("KY")) {
                    foundSem = true;
                }
                if (val.contains("CO LMS") || val.contains("TONG HOC PHAN") || val.contains("TONG SO HOC PHAN") || val.contains("TONG HP")) {
                    foundNumericHeader = true;
                }
            }
            if (foundSem && foundNumericHeader) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = stripAccentsUpper(getCellString(row.getCell(c), evaluator));
                    if (val.contains("STT")) {
                        colStt = c;
                    } else if (val.contains("HOC KY") || val.contains("HOC KI") || val.equals("KY")) {
                        colSem = c;
                    } else if (val.contains("NAM HOC") || val.equals("NAM")) {
                        colYear = c;
                    } else if ((val.contains("CO LMS") || val.contains("QUAN LY TREN LMS") || val.contains("HP LMS"))
                            && !val.contains("TY LE") && !val.contains("%")) {
                        colLms = c;
                    } else if ((val.contains("TONG")) && !val.contains("TY LE") && !val.contains("%")) {
                        colTotal = c;
                    } else if (val.contains("GHI CHU") || val.contains("NOTES")) {
                        colNotes = c;
                    }
                }
                break;
            }
        }

        if (headerRowIdx < 0) {
            // Standard template fallback: Row 4 (0-based 3) with STT | Học kỳ | Năm học | Số HP có LMS | Tổng HP
            headerRowIdx = 3;
            colYear = 2;
        }

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            int excelRowNum = r + 1;
            String sttRaw = getCellString(row.getCell(colStt), evaluator);
            String semRaw = getCellString(row.getCell(colSem), evaluator);
            String yearRaw = colYear >= 0 ? getCellString(row.getCell(colYear), evaluator) : "";

            String sttUpper = stripAccentsUpper(sttRaw);
            String semUpper = stripAccentsUpper(semRaw);
            if (sttUpper.startsWith("GHI CHU") || sttUpper.startsWith("LUU Y") || sttUpper.startsWith("TONG CONG")
                    || semUpper.startsWith("GHI CHU") || semUpper.startsWith("LUU Y")) {
                break;
            }

            String lmsStr = getCellString(row.getCell(colLms), evaluator);
            String totalStr = getCellString(row.getCell(colTotal), evaluator);
            String rowNote = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            // Skip completely unfilled rows (e.g. blank template rows or trailing empty rows)
            if (lmsStr.isEmpty() && totalStr.isEmpty()) {
                continue;
            }

            // Strictly validate Học kỳ & Năm học for any row containing numeric data
            String semester = normalizeSemester(semRaw);
            String schoolYear = colYear >= 0 ? normalizeSchoolYear(yearRaw) : null;
            if (schoolYear == null) {
                // Allow combined format in Học kỳ cell (e.g. "HK1 2025-2026" or "Học kỳ 1 năm học 2025-2026")
                schoolYear = normalizeSchoolYear(semRaw);
            }

            boolean periodInvalid = false;
            if (semester == null) {
                validationErrors.add("Dòng " + excelRowNum + ": Học kỳ \"" + semRaw
                        + "\" không hợp lệ. Vui lòng chọn hoặc nhập đúng định dạng HK1, HK2 hoặc HK3.");
                periodInvalid = true;
            }
            if (schoolYear == null) {
                String shownYear = colYear >= 0 ? yearRaw : semRaw;
                validationErrors.add("Dòng " + excelRowNum + ": Năm học \"" + shownYear
                        + "\" không hợp lệ. Vui lòng nhập theo định dạng YYYY-YYYY (ví dụ: 2025-2026).");
                periodInvalid = true;
            }
            if (periodInvalid) {
                continue;
            }

            Integer lmsVal = parseNonNegativeInt(row.getCell(colLms), evaluator);
            Integer totalVal = parseNonNegativeInt(row.getCell(colTotal), evaluator);

            if (lmsVal == null || totalVal == null) {
                validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                        + "): Số học phần có LMS và Tổng học phần phải là số nguyên không âm.");
                continue;
            }
            if (totalVal <= 0) {
                validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                        + "): Tổng học phần phải lớn hơn 0.");
                continue;
            }
            if (lmsVal > totalVal) {
                validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                        + "): Số học phần có LMS (" + lmsVal + ") không được vượt quá Tổng học phần (" + totalVal + ").");
                continue;
            }

            String periodCode = "TERM_" + schoolYear + "_" + semester;
            if (parsedMap.containsKey(periodCode)) {
                validationErrors.add("Dòng " + excelRowNum + ": Học kỳ " + semester + " (" + schoolYear
                        + ") bị trùng lặp trong tệp Excel.");
                continue;
            }

            double ratio = Math.round(((double) lmsVal / totalVal) * 10000.0) / 100.0;
            LmsSummaryRecord rec = new LmsSummaryRecord();
            rec.periodCode = periodCode;
            rec.semester = semester;
            rec.schoolYear = schoolYear;
            rec.lmsManagedCourses = lmsVal;
            rec.totalCourses = totalVal;
            rec.ratio = ratio;
            rec.notes = rowNote;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/d801/save & POST /kpi/d801/manual-summary
    //    Save quick manual counts (Số học phần có LMS & Tổng học phần) & sync KPI
    // -------------------------------------------------------------------------
    @PostMapping({ "/save", "/manual-summary" })
    public ResponseEntity<String> saveManualSummary(@RequestBody String payload) {
        JSONObject res = new JSONObject();
        try {
            JSONObject body = new JSONObject(payload != null && !payload.isBlank() ? payload : "{}");
            String rawPeriod = body.optString("period", "").trim();
            if (rawPeriod.isEmpty()) {
                rawPeriod = body.optString("period_code", "TERM_2025-2026_HK1").trim();
            }
            String periodCode = normalizePeriod(rawPeriod, "TERM_2025-2026_HK1");
            String[] parts = extractSemesterAndYear(periodCode);

            Integer lmsManaged = extractOptionalInt(body, "lms_managed_courses", "managed_courses");
            Integer total = extractOptionalInt(body, "total_courses");

            if (total == null || lmsManaged == null || total <= 0 || lmsManaged < 0 || lmsManaged > total) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu D8.01 không hợp lệ: Tổng học phần > 0 và 0 ≤ Số học phần có LMS ≤ Tổng học phần.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            double ratio = Math.round(((double) lmsManaged / total) * 10000.0) / 100.0;

            LmsSummaryRecord rec = new LmsSummaryRecord();
            rec.periodCode = periodCode;
            rec.semester = parts[0];
            rec.schoolYear = parts[1];
            rec.lmsManagedCourses = lmsManaged;
            rec.totalCourses = total;
            rec.ratio = ratio;

            String customNotes = body.optString("notes", "").trim();
            String calcNote = !customNotes.isEmpty() ? customNotes : buildCalcNote(rec, null);

            Integer updatedBy = extractOptionalInt(body, "uploaded_by", "updated_by");

            upsertSummaryRecord(rec, "MANUAL_SUMMARY", calcNote, updatedBy);
            syncToKpiDataPoints(periodCode, ratio, calcNote, "MANUAL_SUMMARY");
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI D8.01 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving D8.01 manual summary", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu D8.01: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/d801/data
    //    Retrieve summary records across periods + active period details
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "raw_period", required = false) String rawPeriodParam) {
        try {
            String effectivePeriod = (period != null && !period.isBlank()) ? period : rawPeriodParam;
            String targetPeriod = normalizePeriod(effectivePeriod, "TERM_2025-2026_HK1");
            JSONObject res = buildDataResponse(targetPeriod);
            res.put("status", "SUCCESS");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error retrieving D8.01 data", e);
            return ResponseEntity.internalServerError()
                    .body("{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    // -------------------------------------------------------------------------
    // 5. GET /kpi/d801/ratio
    //    Get current ratio for a period
    // -------------------------------------------------------------------------
    @GetMapping("/ratio")
    public ResponseEntity<String> getRatio(@RequestParam(value = "period", required = false) String period) {
        try {
            String normPeriod = normalizePeriod(period, "TERM_2025-2026_HK1");
            String legacyPeriod = toLegacySemesterCode(normPeriod);
            String rawPeriod = period != null ? period.trim() : normPeriod;

            List<Map<String, Object>> summaries = jdbcTemplate.queryForList(
                    "SELECT TOP 1 total_courses, lms_managed_courses, ratio FROM dbo.kpi_d801_lms_summary " +
                            "WHERE period_code = ? OR period_code = ? OR period_code = ? ORDER BY updated_at DESC",
                    normPeriod, legacyPeriod, rawPeriod);

            int managedCount = 0;
            int totalCourses = 0;
            double ratio = 0.0;

            if (!summaries.isEmpty()) {
                Map<String, Object> sm = summaries.get(0);
                totalCourses = sm.get("total_courses") != null ? ((Number) sm.get("total_courses")).intValue() : 0;
                managedCount = sm.get("lms_managed_courses") != null ? ((Number) sm.get("lms_managed_courses")).intValue() : 0;
                ratio = sm.get("ratio") != null ? ((Number) sm.get("ratio")).doubleValue() : 0.0;
            }

            JSONObject res = new JSONObject();
            res.put("status", "SUCCESS");
            res.put("period_code", normPeriod);
            res.put("total_courses", totalCourses);
            res.put("lms_managed_courses", managedCount);
            res.put("ratio", ratio);

            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error retrieving D8.01 ratio", e);
            return ResponseEntity.internalServerError()
                    .body("{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    // -------------------------------------------------------------------------
    // 6. DELETE /kpi/d801/data
    //    Clear data for a period
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        try {
            String normPeriod = normalizePeriod(period, "TERM_2025-2026_HK1");
            String legacyPeriod = toLegacySemesterCode(normPeriod);
            String rawPeriod = period != null ? period.trim() : normPeriod;

            if (batchLedgerService != null) {
                if (batchLedgerService.isPeriodApproved("D8.01", normPeriod)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.01", normPeriod);
                }
                ensureLegacySeededD801(normPeriod);
                batchLedgerService.deleteAllBatches(
                    "D8.01", normPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    "Xóa toàn bộ các đợt dữ liệu D8.01 trong kỳ"
                );
                jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_d801_lms_summary WHERE period_code = ? OR period_code = ? OR period_code = ?",
                    normPeriod, legacyPeriod, rawPeriod);
                invalidateKpiCache();
                JSONObject payload = buildDataResponse(normPeriod);
                payload.put("status", "SUCCESS");
                payload.put("message", "Đã xóa toàn bộ các đợt dữ liệu D8.01 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok(payload.toString());
            }

            jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_d801_lms_courses WHERE period_code = ? OR period_code = ? OR period_code = ?",
                    normPeriod, legacyPeriod, rawPeriod);
            jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_d801_lms_summary WHERE period_code = ? OR period_code = ? OR period_code = ?",
                    normPeriod, legacyPeriod, rawPeriod);

            return ResponseEntity.ok("{\"status\":\"SUCCESS\",\"message\":\"Đã xóa dữ liệu D8.01 cho kỳ " + normPeriod + "\"}");
        } catch (Exception e) {
            log.error("Error deleting D8.01 data", e);
            return ResponseEntity.internalServerError()
                    .body("{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchD801(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String normPeriod = normalizePeriod(period, "TERM_2025-2026_HK1");
        if (batchLedgerService.isPeriodApproved("D8.01", normPeriod)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.01", normPeriod);
        }
        ensureLegacySeededD801(normPeriod);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
            "D8.01", normPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesD801(normPeriod, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataResponse(normPeriod);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId)
            .put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng." : "Đã xóa đợt dữ liệu và tính lại tỷ lệ D8.01.");
        return ResponseEntity.ok(payload.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchD801(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String normPeriod = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, "TERM_2025-2026_HK1");
        boolean ok = batchLedgerService.updateBatchMetadata(
            "D8.01", normPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
            body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
            body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null
        );
        if (!ok) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        JSONObject payload = buildDataResponse(normPeriod);
        payload.put("status", "SUCCESS");
        return ResponseEntity.ok(payload.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchD801(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String normPeriod = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, "TERM_2025-2026_HK1");
        if (batchLedgerService.isPeriodApproved("D8.01", normPeriod)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.01", normPeriod);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
            "D8.01", normPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesD801(normPeriod, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataResponse(normPeriod);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId)
            .put("message", "Đã khôi phục thành công dữ liệu D8.01 từ lịch sử.");
        return ResponseEntity.ok(payload.toString());
    }

    private void ensureLegacySeededD801(String normPeriod) {
        if (batchLedgerService == null) return;
        try {
            String legacyPeriod = toLegacySemesterCode(normPeriod);
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, total_courses, lms_managed_courses, ratio, input_method, notes, updated_by " +
                "FROM dbo.kpi_d801_lms_summary WHERE period_code = ? OR period_code = ? ORDER BY updated_at DESC",
                normPeriod, legacyPeriod);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = r.get("total_courses") instanceof Number ? ((Number) r.get("total_courses")).intValue() : 0;
            int managed = r.get("lms_managed_courses") instanceof Number ? ((Number) r.get("lms_managed_courses")).intValue() : 0;
            double ratio = r.get("ratio") instanceof Number ? ((Number) r.get("ratio")).doubleValue() : 0.0;
            String[] parts = extractSemesterAndYear(normPeriod);
            String label = parts[0] + " (" + parts[1] + ")";
            batchLedgerService.ensureLegacyRosterSeeded(
                "D8.01", normPeriod, label,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, "LEGACY_D801_" + normPeriod,
                KpiShortFormController.ShortShape.RATIO, (double) managed, (double) total, ratio, 1,
                Objects.toString(r.get("input_method"), "EXCEL_UPLOAD"), null,
                Objects.toString(r.get("notes"), null),
                r.get("updated_by") instanceof Number ? ((Number) r.get("updated_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededD801 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchUploadD801(
            LmsSummaryRecord rec, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, boolean sharedDenominator,
            boolean dryRun, boolean confirmWarnings) {
        String pCode = rec.periodCode;
        String label = rec.semester + " (" + rec.schoolYear + ")";
        if (!dryRun && batchLedgerService.isPeriodApproved("D8.01", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.01", pCode);
        }
        ensureLegacySeededD801(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
            "D8.01", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "D8.01";
        incoming.periodCode = pCode;
        incoming.reportPeriodLabel = label;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) rec.lmsManagedCourses;
        incoming.denominator = (double) rec.totalCourses;
        incoming.sharedDenominator = sharedDenominator;
        incoming.computedValue = rec.ratio;
        incoming.rowCount = 1;
        incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel;
        incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.notes = (rec.notes != null && !rec.notes.isEmpty()) ? rec.notes : buildCalcNote(rec, originalFilename);
        incoming.uploadedBy = uploadedBy;
        incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse("D8.01", pCode, label, "%", batchLedgerService.isPeriodApproved("D8.01", pCode), preview);
        }
        if (preview.requiresModeSelection) {
            return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        }
        if (preview.hasHardErrors()) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        }
        if (preview.hasWarnings() && !confirmWarnings) {
            return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);
        }

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);

        recomputeSummaryFromActiveBatchesD801(pCode, committed.activeBatches, committed.aggregate, uploadedBy);
        JSONObject payload = buildDataResponse(pCode);
        payload.put("status", "SUCCESS")
            .put("operation_id", committed.operationId)
            .put("upload_mode", committed.uploadMode.name())
            .put("active_batch_count", committed.activeBatches.size())
            .put("uploaded_count", 1)
            .put("batch_id", committed.createdBatch.batchId)
            .put("file_name", originalFilename)
            .put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho D8.01 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                : String.format("Tải lên và đồng bộ dữ liệu KPI D8.01 thành công (%.2f%%).", rec.ratio));
        return ResponseEntity.ok(payload.toString());
    }

    private void recomputeSummaryFromActiveBatchesD801(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
                                                       KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        String legacyPeriod = toLegacySemesterCode(periodCode);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_d801_lms_summary WHERE period_code = ? OR period_code = ?", periodCode, legacyPeriod);
            invalidateKpiCache();
            return;
        }
        int managed = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int total = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        double ratio = agg.computedValue;
        String[] parts = extractSemesterAndYear(periodCode);
        LmsSummaryRecord rec = new LmsSummaryRecord();
        rec.periodCode = periodCode;
        rec.semester = parts[0];
        rec.schoolYear = parts[1];
        rec.lmsManagedCourses = managed;
        rec.totalCourses = total;
        rec.ratio = ratio;

        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String note = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %s (%s) có %,d / %,d học phần quản lý trên LMS → Tỷ lệ D8.01: %.2f%%.",
                activeBatches.size(), rec.semester, rec.schoolYear, managed, total, ratio)
            : (latest.notes != null && !latest.notes.isEmpty() ? latest.notes : buildCalcNote(rec, latest.fileName));
        upsertSummaryRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", note, actorId);
        syncToKpiDataPoints(periodCode, ratio, note, "EXCEL_UPLOAD");
        invalidateKpiCache();
    }

    // -------------------------------------------------------------------------
    // Persistence, KPI Sync & Response Builders
    // -------------------------------------------------------------------------
    private void upsertSummaryRecord(LmsSummaryRecord rec, String inputMethod, String calcNote, Integer updatedBy) {
        jdbcTemplate.update(
                "MERGE dbo.kpi_d801_lms_summary AS target " +
                        "USING (SELECT ? AS period_code) AS source ON target.period_code = source.period_code " +
                        "WHEN MATCHED THEN UPDATE SET total_courses = ?, lms_managed_courses = ?, ratio = ?, input_method = ?, notes = ?, updated_by = ?, updated_at = SYSDATETIME() " +
                        "WHEN NOT MATCHED THEN INSERT (period_code, total_courses, lms_managed_courses, ratio, input_method, notes, updated_by, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, SYSDATETIME());",
                rec.periodCode, rec.totalCourses, rec.lmsManagedCourses, rec.ratio, inputMethod, calcNote, updatedBy,
                rec.periodCode, rec.totalCourses, rec.lmsManagedCourses, rec.ratio, inputMethod, calcNote, updatedBy);
    }

    private String buildCalcNote(LmsSummaryRecord rec, String fileName) {
        String prefix = fileName != null
                ? String.format("[Từ tệp \"%s\"]: ", fileName)
                : "[Nhập trực tiếp]: ";
        return String.format(
                "%s%s (%s) có %,d / %,d học phần được quản lý trên LMS → Tỷ lệ D8.01: %.2f%%.",
                prefix, rec.semester, rec.schoolYear, rec.lmsManagedCourses, rec.totalCourses, rec.ratio);
    }

    private void syncToKpiDataPoints(String periodCode, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'D8.01' AND (is_deleted = 0 OR is_deleted IS NULL)",
                        Integer.class);
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition D8.01 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? AND cycle_id = 6",
                        Integer.class, periodCode);
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for D8.01.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiD801Controller', is_auto_locked = 1 WHERE data_id = ?",
                        actualValue, notes, entrySource, dataId);
            } else {
                jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiD801Controller', 1)",
                        kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI D8.01 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "D8.01");
        res.put("active_period", targetPeriod);
        res.put("period_code", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
                "SELECT id, period_code, total_courses, lms_managed_courses, ratio, input_method, notes, updated_at " +
                        "FROM dbo.kpi_d801_lms_summary ORDER BY period_code ASC");

        String targetCanonical = KpiPeriodValidationHelper.canonicalKey(targetPeriod);

        List<JSONObject> parsedRows = new ArrayList<>();
        JSONObject activeRow = null;

        for (Map<String, Object> row : dbRows) {
            String pCode = Objects.toString(row.get("period_code"), "");
            String[] semYear = extractSemesterAndYear(pCode);
            int total = row.get("total_courses") != null ? ((Number) row.get("total_courses")).intValue() : 0;
            int managed = row.get("lms_managed_courses") != null ? ((Number) row.get("lms_managed_courses")).intValue() : 0;
            double ratio = row.get("ratio") != null ? ((Number) row.get("ratio")).doubleValue() : 0.0;

            JSONObject jo = new JSONObject();
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("semester", semYear[0]);
            jo.put("school_year", semYear[1]);
            jo.put("lms_managed_courses", managed);
            jo.put("total_courses", total);
            jo.put("unmanaged_courses", Math.max(0, total - managed));
            jo.put("ratio", ratio);
            jo.put("input_method", Objects.toString(row.get("input_method"), "EXCEL_UPLOAD"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("updated_at", row.get("updated_at") != null ? row.get("updated_at").toString() : "");
            parsedRows.add(jo);

            if (KpiPeriodValidationHelper.canonicalKey(pCode).equals(targetCanonical)) {
                activeRow = jo;
            }
        }

        // Sort chronologically by school_year ASC, semester ASC
        parsedRows.sort(Comparator
                .comparing((JSONObject o) -> o.optString("school_year", ""))
                .thenComparing(o -> o.optString("semester", "")));

        JSONArray rowsArr = new JSONArray();
        for (JSONObject jo : parsedRows) {
            rowsArr.put(jo);
        }

        res.put("rows", rowsArr);
        if (activeRow != null) {
            int managed = activeRow.optInt("lms_managed_courses", 0);
            int total = activeRow.optInt("total_courses", 0);
            double ratio = activeRow.optDouble("ratio", 0.0);
            String note = activeRow.optString("notes", "");
            if (note.isEmpty() && total > 0) {
                note = String.format(
                        "[Kê khai học phần LMS]: %s (%s) có %,d / %,d học phần được quản lý trên LMS → Tỷ lệ D8.01: %.2f%%.",
                        activeRow.optString("semester", ""), activeRow.optString("school_year", ""),
                        managed, total, ratio);
            }

            res.put("active_row", activeRow);
            res.put("active_period_code", activeRow.getString("period_code"));
            res.put("active_rate", ratio);
            res.put("total_courses", total);
            res.put("lms_managed_courses", managed);
            res.put("unmanaged_courses", Math.max(0, total - managed));
            res.put("ratio", ratio);
            res.put("calc_note", note);
        } else {
            res.put("active_rate", JSONObject.NULL);
            res.put("total_courses", 0);
            res.put("lms_managed_courses", 0);
            res.put("unmanaged_courses", 0);
            res.put("ratio", 0.0);
            res.put("calc_note", "");
        }

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededD801(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(
                res, "D8.01", targetPeriod,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG
            );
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

    private Integer extractOptionalInt(JSONObject body, String... keys) {
        for (String k : keys) {
            if (body.has(k) && !body.isNull(k)) {
                String raw = body.optString(k, "").trim();
                if (!raw.isEmpty()) {
                    try {
                        return Integer.parseInt(raw.replaceAll("[,\\s]", ""));
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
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

    private static class LmsSummaryRecord {
        String periodCode;
        String semester;
        String schoolYear;
        int lmsManagedCourses;
        int totalCourses;
        double ratio;
        String notes;
    }
}
