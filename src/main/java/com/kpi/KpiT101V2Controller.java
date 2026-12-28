package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Types;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT101V2Controller - REST endpoints for KPI T1.01 v2 (manual Excel upload, no web scraper).
 *
 * Definition:
 *   "Tỷ lệ sinh viên nhập học / Số lượng sinh viên trúng tuyển"
 *   = (Số SV nhập học thực tế / Số lượng sinh viên trúng tuyển) × 100%
 *
 * Cycle:
 *   - Matches DB cycle for T1.01: Năm học (cycle_id = 7, SCHOOLYEAR_YYYY-YYYY).
 *   - Also accepts explicit ANNUAL_YYYY / YEAR_YYYY period inputs if supplied.
 *
 * Isolation & reversibility:
 *   - Persists exclusively to dbo.kpi_t101_admitted_manual_data (V110).
 *   - Legacy v1 endpoints (/kpi/t101/*) and tables remain completely untouched.
 */
@RestController
@RequestMapping({"/api/kpi/t101/v2", "/kpi/t101/v2"})
public class KpiT101V2Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT101V2Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t101_nhap_hoc_trung_tuyen.xlsx";
    private static final String KPI_CODE = "T1.01";
    private static final String VERSION_TAG = "v2_admitted_manual";
    private static final Pattern SCHOOL_YEAR_PATTERN = Pattern.compile("(\\d{4})\\s*[-–_]\\s*(\\d{4})");
    private static final Pattern EXPLICIT_ANNUAL_PATTERN = Pattern.compile("(?i)^(?:ANNUAL|YEAR)[_\\-\\s]*(20\\d{2})$");
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(20\\d{2})\\b");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @Autowired(required = false)
    private KpiSourcePrecedenceService sourcePrecedenceService;

    @PostConstruct
    public void init() {
        // Table dbo.kpi_t101_admitted_manual_data is managed via migration V110.
    }

    private String normalizePeriod(String period, int fallbackYear) {
        if (period != null && !period.trim().isEmpty()) {
            String trimmed = period.trim();
            Matcher syMatcher = SCHOOL_YEAR_PATTERN.matcher(trimmed);
            if (syMatcher.find()) {
                return "SCHOOLYEAR_" + syMatcher.group(1) + "-" + syMatcher.group(2);
            }
            Matcher annualMatcher = EXPLICIT_ANNUAL_PATTERN.matcher(trimmed);
            if (annualMatcher.find()) {
                return "ANNUAL_" + annualMatcher.group(1);
            }
            Matcher yrMatcher = YEAR_PATTERN.matcher(trimmed);
            if (yrMatcher.find()) {
                int y = Integer.parseInt(yrMatcher.group(1));
                return "SCHOOLYEAR_" + y + "-" + (y + 1);
            }
        }
        int safeYear = (fallbackYear >= 2000 && fallbackYear <= 2100) ? fallbackYear : 2025;
        return "SCHOOLYEAR_" + safeYear + "-" + (safeYear + 1);
    }

    private String extractSchoolYear(String normalizedPeriod) {
        if (normalizedPeriod != null) {
            Matcher m = SCHOOL_YEAR_PATTERN.matcher(normalizedPeriod);
            if (m.find()) {
                return m.group(1) + "-" + m.group(2);
            }
        }
        return null;
    }

    private int extractYear(String normalizedPeriod, int fallbackYear) {
        if (normalizedPeriod != null) {
            Matcher sy = SCHOOL_YEAR_PATTERN.matcher(normalizedPeriod);
            if (sy.find()) {
                return Integer.parseInt(sy.group(1));
            }
            Matcher m = Pattern.compile("(20\\d{2})").matcher(normalizedPeriod);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        return (fallbackYear >= 2000 && fallbackYear <= 2100) ? fallbackYear : 2025;
    }

    private String formatPeriodLabel(String normalizedPeriod, String schoolYear, int admissionYear) {
        if (schoolYear != null && !schoolYear.isBlank()) {
            return schoolYear;
        }
        if (normalizedPeriod != null && normalizedPeriod.startsWith("ANNUAL_")) {
            return String.valueOf(admissionYear);
        }
        return String.valueOf(admissionYear);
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

    private ResponseEntity<String> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(new JSONObject().put("status", "ERROR").put("message", message).toString());
    }

    private ResponseEntity<String> jsonConflict(KpiSourcePrecedenceService.ConflictCheckResult conflict) {
        JSONObject obj = new JSONObject();
        obj.put("status", "CONFLICT");
        obj.put("conflict_type", "ADMIN_SHORT_LOCKED");
        obj.put("existing_profile", conflict.existingProfile);
        obj.put("existing_value", conflict.existingValue != null ? conflict.existingValue : JSONObject.NULL);
        obj.put("message", conflict.message);
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(obj.toString());
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t101/v2/template - Download LONG v2 Excel template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            byte[] data = KpiTemplateProfileHelper.loadCanonicalTemplate(
                    TEMPLATE_FILENAME,
                    KpiTemplateProfileHelper.PROFILE_LONG,
                    null
            );
            if (data == null || data.length == 0) {
                return ResponseEntity.notFound().build();
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading T1.01 v2 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t101/v2/upload - Upload Excel (Năm học, Trúng tuyển, Nhập học)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadAdmittedData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "year", defaultValue = "2025") int year,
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

        if (file == null || file.isEmpty()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Tệp Excel không được để trống.");
        }

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            return jsonError(HttpStatus.BAD_REQUEST, "Không thể đọc dữ liệu tệp Excel: " + e.getMessage());
        }

        String profileError = KpiTemplateProfileHelper.validateUploadedTemplate(
                fileBytes, KPI_CODE, KpiTemplateProfileHelper.PROFILE_LONG, false
        );
        if (profileError != null) {
            return jsonError(HttpStatus.BAD_REQUEST, profileError);
        }

        String originalFilename = (file.getOriginalFilename() != null && !file.getOriginalFilename().isBlank())
                ? file.getOriginalFilename()
                : TEMPLATE_FILENAME;

        try (InputStream is = new ByteArrayInputStream(fileBytes);
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet sheet = findFirstDataSheet(workbook);
            if (sheet == null) {
                return jsonError(HttpStatus.BAD_REQUEST, "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
            }

            // Locate header row (rows 0..15)
            int headerRowIdx = -1;
            int colPeriod = -1;
            int colAdmitted = -1;
            int colEnrolled = -1;
            boolean sawLegacyQuotaHeader = false;
            boolean sawAdmittedHeader = false;

            for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                int rPeriod = -1;
                int rAdmitted = -1;
                int rEnrolled = -1;

                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row, c, evaluator));
                    if (h.isEmpty()) continue;

                    if (h.contains("chi tieu") || h.contains("ke hoach")
                            || h.contains("ma xet tuyen") || h.contains("ma nganh")) {
                        sawLegacyQuotaHeader = true;
                    }
                    if (h.contains("trung tuyen")) {
                        sawAdmittedHeader = true;
                        rAdmitted = c;
                    } else if ((h.contains("nam hoc") || h.equals("nam") || h.startsWith("nam ")
                            || h.startsWith("nam(") || h.contains("nam tuyen sinh")) && !h.contains("hoc ky")) {
                        rPeriod = c;
                    } else if (h.contains("nhap hoc") || h.contains("thuc te")) {
                        rEnrolled = c;
                    }
                }

                if (rAdmitted != -1 && rEnrolled != -1) {
                    headerRowIdx = r;
                    colPeriod = rPeriod;
                    colAdmitted = rAdmitted;
                    colEnrolled = rEnrolled;
                    break;
                }
            }

            if (headerRowIdx == -1) {
                if (sawLegacyQuotaHeader && !sawAdmittedHeader) {
                    return jsonError(HttpStatus.BAD_REQUEST,
                            "Biểu mẫu Excel này thuộc phiên bản cũ (Chỉ tiêu tuyển sinh). Vui lòng tải biểu mẫu T1.01 mới (Số lượng sinh viên trúng tuyển / Số SV nhập học thực tế).");
                }
                return jsonError(HttpStatus.BAD_REQUEST,
                        "Không tìm thấy cột 'Số lượng sinh viên trúng tuyển' và 'Số SV nhập học thực tế' trong tệp Excel. Vui lòng sử dụng đúng biểu mẫu T1.01 mới.");
            }

            int effectiveColPeriod = colPeriod != -1 ? colPeriod : 0;
            String expectedPeriod = normalizePeriod(period, year);
            String expectedSchoolYear = extractSchoolYear(expectedPeriod);
            int expectedYear = extractYear(expectedPeriod, year);

            String matchedPeriodCode = null;
            Integer matchedAdmitted = null;
            Integer matchedEnrolled = null;
            boolean foundRow = false;
            Set<String> filePeriods = new LinkedHashSet<>();

            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                String firstCellNorm = normalizeText(getCellString(row, 0, evaluator));
                if (firstCellNorm.startsWith("ghi chu") || firstCellNorm.startsWith("luu y")
                        || firstCellNorm.startsWith("huong dan") || firstCellNorm.startsWith("tong")) {
                    break;
                }

                boolean hasPeriodVal = hasCellValue(row, effectiveColPeriod);
                boolean hasAdmittedVal = hasCellValue(row, colAdmitted);
                boolean hasEnrolledVal = hasCellValue(row, colEnrolled);
                if (!hasPeriodVal && !hasAdmittedVal && !hasEnrolledVal) {
                    continue;
                }

                String rowPeriodCode = null;
                if (hasPeriodVal) {
                    String periodStr = getCellString(row, effectiveColPeriod, evaluator);
                    Matcher sy = SCHOOL_YEAR_PATTERN.matcher(periodStr);
                    if (sy.find()) {
                        rowPeriodCode = "SCHOOLYEAR_" + sy.group(1) + "-" + sy.group(2);
                    } else {
                        Matcher ym = YEAR_PATTERN.matcher(periodStr);
                        if (ym.find()) {
                            rowPeriodCode = "ANNUAL_" + ym.group(1);
                        }
                    }
                }
                if (rowPeriodCode != null) {
                    filePeriods.add(rowPeriodCode);
                }

                Double admittedRaw = hasAdmittedVal ? getCellDouble(row, colAdmitted, evaluator) : null;
                Double enrolledRaw = hasEnrolledVal ? getCellDouble(row, colEnrolled, evaluator) : null;

                if (admittedRaw == null || enrolledRaw == null) {
                    return jsonError(HttpStatus.BAD_REQUEST,
                            "Dòng " + (r + 1) + ": Vui lòng nhập đầy đủ số nguyên cho 'Số lượng sinh viên trúng tuyển' và 'Số SV nhập học thực tế'.");
                }
                if (Math.floor(admittedRaw) != admittedRaw) {
                    return jsonError(HttpStatus.BAD_REQUEST,
                            "Dòng " + (r + 1) + ": Số lượng sinh viên trúng tuyển phải là số nguyên dương (> 0).");
                }
                if (Math.floor(enrolledRaw) != enrolledRaw) {
                    return jsonError(HttpStatus.BAD_REQUEST,
                            "Dòng " + (r + 1) + ": Số SV nhập học thực tế phải là số nguyên không âm (≥ 0).");
                }

                matchedPeriodCode = rowPeriodCode;
                matchedAdmitted = admittedRaw.intValue();
                matchedEnrolled = enrolledRaw.intValue();
                foundRow = true;
            }

            if (!foundRow) {
                return jsonError(HttpStatus.BAD_REQUEST,
                        "Không tìm thấy dòng dữ liệu tuyển sinh hợp lệ trong tệp Excel.");
            }

            if (matchedPeriodCode == null) {
                return jsonError(HttpStatus.BAD_REQUEST,
                        "Vui lòng nhập Năm học hợp lệ (định dạng yyyy-yyyy, ví dụ: 2025-2026) trong tệp Excel.");
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(expectedPeriod, filePeriods);
            if (periodMismatchErr != null) {
                return jsonError(HttpStatus.BAD_REQUEST, periodMismatchErr);
            }

            String validationError = validateAdmittedEnrolled(matchedAdmitted, matchedEnrolled);
            if (validationError != null) {
                return jsonError(HttpStatus.BAD_REQUEST, validationError);
            }

            final String normalizedPeriod = expectedPeriod;
            final String effectiveSchoolYear = expectedSchoolYear;
            final int effectiveYear = expectedYear;
            final String periodLabel = formatPeriodLabel(normalizedPeriod, effectiveSchoolYear, effectiveYear);
            final int finalAdmitted = matchedAdmitted;
            final int finalEnrolled = matchedEnrolled;
            final double rate = computeRate(finalEnrolled, finalAdmitted);

            if (!dryRun && sourcePrecedenceService != null) {
                KpiSourcePrecedenceService.ConflictCheckResult conflict = sourcePrecedenceService.checkConflict(
                        KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false
                );
                if (conflict.conflict) {
                    return jsonConflict(conflict);
                }
            }

            if (batchLedgerService != null) {
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = KPI_CODE;
                incoming.periodCode = normalizedPeriod;
                incoming.reportPeriodLabel = periodLabel;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) finalEnrolled;
                incoming.denominator = (double) finalAdmitted;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rate;
                incoming.rowCount = 1;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;

                return batchLedgerService.executeSummaryMultiBatchUpload(
                        incoming,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId,
                        dryRun,
                        confirmWarnings,
                        "%",
                        () -> ensureLegacySeeded(normalizedPeriod, effectiveSchoolYear, effectiveYear),
                        committed -> recomputeFromActiveBatches(
                                normalizedPeriod, effectiveSchoolYear, effectiveYear,
                                committed.activeBatches, committed.aggregate, uploadedBy),
                        () -> buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear)
                );
            }

            String batchId = UUID.randomUUID().toString();
            String calcNote = buildCalcNote(originalFilename, effectiveSchoolYear, effectiveYear,
                    finalEnrolled, finalAdmitted, rate, "EXCEL_UPLOAD");
            replacePeriodRow(normalizedPeriod, effectiveSchoolYear, effectiveYear, finalAdmitted, finalEnrolled, rate,
                    "EXCEL_UPLOAD", originalFilename, calcNote, uploadedBy, batchId);
            syncToKpiDataPoints(effectiveSchoolYear, effectiveYear, normalizedPeriod, rate, calcNote, "MANUAL_UPLOAD");

            JSONObject payload = buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear);
            payload.put("status", "SUCCESS");
            payload.put("version", VERSION_TAG);
            payload.put("has_data", true);
            payload.put("batch_id", batchId);
            payload.put("file_name", originalFilename);
            payload.put("message", String.format("Tải lên và tính toán chỉ số KPI T1.01 thành công (%.2f%%).", rate));
            payload.put("period_code", normalizedPeriod);
            payload.put("school_year", effectiveSchoolYear != null ? effectiveSchoolYear : JSONObject.NULL);
            payload.put("admission_year", effectiveYear);
            payload.put("total_admitted", finalAdmitted);
            payload.put("total_enrolled", finalEnrolled);
            payload.put("enrollment_rate", rate);
            payload.put("institutional_rate", rate);
            payload.put("calc_note", calcNote);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(payload.toString());

        } catch (Exception e) {
            log.error("Error processing T1.01 v2 upload", e);
            return jsonError(HttpStatus.BAD_REQUEST, "Lỗi xử lý tệp Excel T1.01: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/t101/v2/save - Optional direct JSON save
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody Map<String, Object> body) {
        if (body == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Dữ liệu gửi lên không hợp lệ.");
        }

        int fallbackYear = parseIntObj(body.get("year") != null ? body.get("year") : body.get("admission_year"), 2025);
        String periodRaw = body.get("period") != null
                ? String.valueOf(body.get("period"))
                : (body.get("school_year") != null ? String.valueOf(body.get("school_year")) : null);
        String normalizedPeriod = normalizePeriod(periodRaw, fallbackYear);
        String effectiveSchoolYear = extractSchoolYear(normalizedPeriod);
        int effectiveYear = extractYear(normalizedPeriod, fallbackYear);

        Double admittedRaw = parseDoubleObj(body.get("admitted_count"));
        Double enrolledRaw = parseDoubleObj(body.get("enrolled_count"));

        if (admittedRaw == null || Math.floor(admittedRaw) != admittedRaw) {
            return jsonError(HttpStatus.BAD_REQUEST, "Số lượng sinh viên trúng tuyển phải là số nguyên dương (> 0).");
        }
        if (enrolledRaw == null || Math.floor(enrolledRaw) != enrolledRaw) {
            return jsonError(HttpStatus.BAD_REQUEST, "Số SV nhập học thực tế phải là số nguyên không âm (≥ 0).");
        }

        int admitted = admittedRaw.intValue();
        int enrolled = enrolledRaw.intValue();
        String validationErr = validateAdmittedEnrolled(admitted, enrolled);
        if (validationErr != null) {
            return jsonError(HttpStatus.BAD_REQUEST, validationErr);
        }

        if (sourcePrecedenceService != null) {
            KpiSourcePrecedenceService.ConflictCheckResult conflict = sourcePrecedenceService.checkConflict(
                    KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false
            );
            if (conflict.conflict) {
                return jsonConflict(conflict);
            }
        }

        Integer uploadedBy = parseIntObjNullable(body.get("uploaded_by"));
        String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : "";
        double rate = computeRate(enrolled, admitted);
        String batchId = UUID.randomUUID().toString();
        String calcNote = !notes.isEmpty()
                ? notes
                : buildCalcNote(null, effectiveSchoolYear, effectiveYear, enrolled, admitted, rate, "MANUAL_DIRECT");

        replacePeriodRow(normalizedPeriod, effectiveSchoolYear, effectiveYear, admitted, enrolled, rate,
                "MANUAL_DIRECT", "Nhập trực tiếp trên hệ thống", calcNote, uploadedBy, batchId);
        syncToKpiDataPoints(effectiveSchoolYear, effectiveYear, normalizedPeriod, rate, calcNote, "MANUAL_DIRECT");

        JSONObject payload = buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear);
        payload.put("status", "SUCCESS");
        payload.put("version", VERSION_TAG);
        payload.put("has_data", true);
        payload.put("batch_id", batchId);
        payload.put("period_code", normalizedPeriod);
        payload.put("school_year", effectiveSchoolYear != null ? effectiveSchoolYear : JSONObject.NULL);
        payload.put("admission_year", effectiveYear);
        payload.put("total_admitted", admitted);
        payload.put("total_enrolled", enrolled);
        payload.put("enrollment_rate", rate);
        payload.put("institutional_rate", rate);
        payload.put("calc_note", calcNote);
        payload.put("message", String.format("Đã lưu và đồng bộ chỉ số KPI T1.01 thành công (%.2f%%).", rate));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(payload.toString());
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/t101/v2/data - Retrieve v2 data for a period/school_year
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "year", defaultValue = "2025") int year,
            @RequestParam(value = "period", required = false) String period) {
        String normalizedPeriod = normalizePeriod(period, year);
        String effectiveSchoolYear = extractSchoolYear(normalizedPeriod);
        int effectiveYear = extractYear(normalizedPeriod, year);
        try {
            JSONObject payload = buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error retrieving T1.01 v2 data", e);
            return jsonError(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE / PATCH / RESTORE batch endpoints (V109 contract)
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "year", defaultValue = "2025") int year,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        String normalizedPeriod = normalizePeriod(period, year);
        String effectiveSchoolYear = extractSchoolYear(normalizedPeriod);
        int effectiveYear = extractYear(normalizedPeriod, year);
        if (batchLedgerService != null) {
            return batchLedgerService.executeDeleteAllBatches(
                    KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    () -> ensureLegacySeeded(normalizedPeriod, effectiveSchoolYear, effectiveYear),
                    () -> {
                        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admitted_manual_data WHERE period_code = ?", normalizedPeriod);
                        invalidateKpiCache();
                    },
                    () -> buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear)
            );
        }
        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admitted_manual_data WHERE period_code = ?", normalizedPeriod);
        invalidateKpiCache();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(new JSONObject().put("status", "SUCCESS").put("has_data", false).put("period_code", normalizedPeriod).toString());
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatch(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "year", defaultValue = "2025") int year,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Batch ledger chưa sẵn sàng.");
        }
        String normalizedPeriod = normalizePeriod(period, year);
        String effectiveSchoolYear = extractSchoolYear(normalizedPeriod);
        int effectiveYear = extractYear(normalizedPeriod, year);
        return batchLedgerService.executeDeleteSingleBatch(
                KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName,
                () -> ensureLegacySeeded(normalizedPeriod, effectiveSchoolYear, effectiveYear),
                outcome -> recomputeFromActiveBatches(normalizedPeriod, effectiveSchoolYear, effectiveYear,
                        outcome.activeBatches, outcome.aggregate, actorId),
                () -> buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear)
        );
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatch(
            @PathVariable("batchId") String batchId,
            @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Batch ledger chưa sẵn sàng.");
        }
        String periodStr = body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null;
        String normalizedPeriod = normalizePeriod(periodStr, 2025);
        String effectiveSchoolYear = extractSchoolYear(normalizedPeriod);
        int effectiveYear = extractYear(normalizedPeriod, 2025);
        return batchLedgerService.executeRenameBatch(
                KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body,
                () -> buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear)
        );
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatch(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Batch ledger chưa sẵn sàng.");
        }
        String periodStr = body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null;
        String normalizedPeriod = normalizePeriod(periodStr, 2025);
        String effectiveSchoolYear = extractSchoolYear(normalizedPeriod);
        int effectiveYear = extractYear(normalizedPeriod, 2025);
        Integer actorId = body != null && body.get("actor_id") instanceof Number
                ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch(
                KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, body,
                outcome -> recomputeFromActiveBatches(normalizedPeriod, effectiveSchoolYear, effectiveYear,
                        outcome.activeBatches, outcome.aggregate, actorId),
                () -> buildDataPayload(effectiveYear, normalizedPeriod, effectiveSchoolYear)
        );
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private String validateAdmittedEnrolled(Integer admitted, Integer enrolled) {
        if (admitted == null || admitted <= 0) {
            return "Số lượng sinh viên trúng tuyển phải là số nguyên dương (> 0).";
        }
        if (enrolled == null || enrolled < 0) {
            return "Số SV nhập học thực tế phải là số nguyên không âm (≥ 0).";
        }
        if (enrolled > admitted) {
            return String.format(
                    "Số SV nhập học thực tế (%,d) không được lớn hơn Số lượng sinh viên trúng tuyển (%,d).",
                    enrolled, admitted
            );
        }
        return null;
    }

    private double computeRate(int enrolled, int admitted) {
        if (admitted <= 0) return 0.0;
        return Math.round((enrolled * 100.0 / admitted) * 100.0) / 100.0;
    }

    private String buildCalcNote(String fileName, String schoolYear, int year,
                                 int enrolled, int admitted, double rate, String sourceMode) {
        String periodDisplay = (schoolYear != null && !schoolYear.isBlank())
                ? ("Năm học " + schoolYear)
                : ("Năm " + year);
        if ("EXCEL_UPLOAD".equals(sourceMode) && fileName != null && !fileName.isBlank()) {
            return String.format(
                    "[Từ tệp Excel \"%s\"]: %s — Nhập học thực tế %,d / %,d sinh viên trúng tuyển → Tỷ lệ T1.01: %.2f%%.",
                    fileName, periodDisplay, enrolled, admitted, rate
            );
        }
        return String.format(
                "[Nhập trực tiếp]: %s — Nhập học thực tế %,d / %,d sinh viên trúng tuyển → Tỷ lệ T1.01: %.2f%%.",
                periodDisplay, enrolled, admitted, rate
        );
    }

    private void ensureLegacySeeded(String normalizedPeriod, String schoolYear, int year) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, school_year, admission_year, admitted_count, enrolled_count, enrollment_rate, " +
                    "source_mode, file_name, notes, uploaded_by, batch_id " +
                    "FROM dbo.kpi_t101_admitted_manual_data WHERE period_code = ? ORDER BY id DESC",
                    normalizedPeriod
            );
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int admitted = r.get("admitted_count") instanceof Number ? ((Number) r.get("admitted_count")).intValue() : 0;
            int enrolled = r.get("enrolled_count") instanceof Number ? ((Number) r.get("enrolled_count")).intValue() : 0;
            double rate = r.get("enrollment_rate") instanceof Number ? ((Number) r.get("enrollment_rate")).doubleValue() : 0.0;
            String label = formatPeriodLabel(normalizedPeriod,
                    r.get("school_year") != null ? String.valueOf(r.get("school_year")) : schoolYear, year);
            batchLedgerService.ensureLegacyRosterSeeded(
                    KPI_CODE, normalizedPeriod, label,
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    Objects.toString(r.get("batch_id"), "LEGACY_T101_V2_" + normalizedPeriod),
                    KpiShortFormController.ShortShape.RATIO,
                    (double) enrolled, (double) admitted, rate, 1,
                    Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"),
                    Objects.toString(r.get("file_name"), null),
                    Objects.toString(r.get("notes"), null),
                    r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeeded (T1.01 v2) notice: {}", e.getMessage());
        }
    }

    private void recomputeFromActiveBatches(
            String normalizedPeriod,
            String schoolYear,
            int year,
            List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg,
            Integer actorId) {

        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admitted_manual_data WHERE period_code = ?", normalizedPeriod);
            invalidateKpiCache();
            return;
        }

        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        int enrolled = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int admitted = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        double rate = agg.computedValue;
        String fileName = activeBatches.size() == 1
                ? (latest.fileName != null ? latest.fileName : TEMPLATE_FILENAME)
                : (activeBatches.size() + " đợt dữ liệu");
        String periodDisplay = (schoolYear != null && !schoolYear.isBlank())
                ? ("Năm học " + schoolYear)
                : ("Năm " + year);
        String notes = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt: %s nhập học %,d / %,d SV trúng tuyển → Tỷ lệ T1.01: %.2f%%.",
                        activeBatches.size(), periodDisplay, enrolled, admitted, rate)
                : buildCalcNote(latest.fileName, schoolYear, year, enrolled, admitted, rate,
                        latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD");

        replacePeriodRow(normalizedPeriod, schoolYear, year, admitted, enrolled, rate,
                latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD",
                fileName, notes, actorId, latest.batchId);
        syncToKpiDataPoints(schoolYear, year, normalizedPeriod, rate, notes,
                "MANUAL_DIRECT".equalsIgnoreCase(latest.sourceMode) ? "MANUAL_DIRECT" : "MANUAL_UPLOAD");
    }

    private void replacePeriodRow(
            String normalizedPeriod,
            String schoolYear,
            int year,
            int admitted,
            int enrolled,
            double rate,
            String sourceMode,
            String fileName,
            String notes,
            Integer uploadedBy,
            String batchId) {

        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admitted_manual_data WHERE period_code = ?", normalizedPeriod);

        String sql = "INSERT INTO dbo.kpi_t101_admitted_manual_data " +
                "(period_code, school_year, admission_year, admitted_count, enrolled_count, enrollment_rate, " +
                " source_mode, file_name, notes, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        jdbcTemplate.update(sql, ps -> {
            ps.setString(1, normalizedPeriod);
            if (schoolYear != null) ps.setNString(2, schoolYear);
            else ps.setNull(2, Types.NVARCHAR);
            ps.setInt(3, year);
            ps.setInt(4, admitted);
            ps.setInt(5, enrolled);
            ps.setBigDecimal(6, BigDecimal.valueOf(rate));
            ps.setNString(7, sourceMode != null ? sourceMode : "EXCEL_UPLOAD");
            ps.setNString(8, fileName);
            ps.setNString(9, notes);
            if (uploadedBy != null) ps.setInt(10, uploadedBy);
            else ps.setNull(10, Types.INTEGER);
            ps.setString(11, batchId);
        });
    }

    private JSONObject buildDataPayload(int year, String normalizedPeriod, String schoolYear) {
        JSONObject result = new JSONObject();

        List<Map<String, Object>> rows;
        if (schoolYear != null && !schoolYear.isBlank()) {
            String sql = "SELECT TOP 1 id, period_code, school_year, admission_year, admitted_count, enrolled_count, " +
                    "       enrollment_rate, source_mode, file_name, notes, uploaded_by, uploaded_at, batch_id " +
                    "FROM dbo.kpi_t101_admitted_manual_data " +
                    "WHERE period_code = ? OR school_year = ? " +
                    "ORDER BY CASE WHEN period_code = ? THEN 0 ELSE 1 END, id DESC";
            rows = jdbcTemplate.queryForList(sql, normalizedPeriod, schoolYear, normalizedPeriod);
        } else {
            String sql = "SELECT TOP 1 id, period_code, school_year, admission_year, admitted_count, enrolled_count, " +
                    "       enrollment_rate, source_mode, file_name, notes, uploaded_by, uploaded_at, batch_id " +
                    "FROM dbo.kpi_t101_admitted_manual_data " +
                    "WHERE period_code = ? " +
                    "ORDER BY id DESC";
            rows = jdbcTemplate.queryForList(sql, normalizedPeriod);
        }

        boolean hasData = rows != null && !rows.isEmpty();

        String storedSchoolYear = schoolYear;
        int storedYear = year;
        int totalAdmitted = 0;
        int totalEnrolled = 0;
        double rate = 0.0;
        String sourceMode = null;
        String fileName = null;
        String notes = null;

        if (hasData) {
            Map<String, Object> r = rows.get(0);
            if (r.get("school_year") != null) storedSchoolYear = String.valueOf(r.get("school_year"));
            if (r.get("admission_year") instanceof Number) storedYear = ((Number) r.get("admission_year")).intValue();
            if (r.get("admitted_count") instanceof Number) totalAdmitted = ((Number) r.get("admitted_count")).intValue();
            if (r.get("enrolled_count") instanceof Number) totalEnrolled = ((Number) r.get("enrolled_count")).intValue();
            if (r.get("enrollment_rate") instanceof Number) rate = ((Number) r.get("enrollment_rate")).doubleValue();
            sourceMode = r.get("source_mode") != null ? String.valueOf(r.get("source_mode")) : null;
            fileName = r.get("file_name") != null ? String.valueOf(r.get("file_name")) : null;
            notes = r.get("notes") != null ? String.valueOf(r.get("notes")) : null;
        }

        result.put("status", "SUCCESS");
        result.put("version", VERSION_TAG);
        result.put("has_data", hasData);
        result.put("kpi_code", KPI_CODE);
        result.put("period_code", normalizedPeriod);
        result.put("school_year", storedSchoolYear != null ? storedSchoolYear : JSONObject.NULL);
        result.put("admission_year", storedYear);
        result.put("total_admitted", totalAdmitted);
        result.put("total_enrolled", totalEnrolled);
        result.put("enrollment_rate", rate);
        result.put("institutional_rate", rate);
        result.put("source_mode", sourceMode != null ? sourceMode : JSONObject.NULL);
        result.put("file_name", fileName != null ? fileName : JSONObject.NULL);
        if (hasData) {
            result.put("calc_note", (notes != null && !notes.isBlank())
                    ? notes
                    : buildCalcNote(fileName, storedSchoolYear, storedYear, totalEnrolled, totalAdmitted, rate, sourceMode));
        }

        if (sourcePrecedenceService != null) {
            KpiSourcePrecedenceService.PeriodSourceStatus srcStatus =
                    sourcePrecedenceService.getPeriodSourceStatus(KPI_CODE, normalizedPeriod);
            if (srcStatus != null) {
                JSONObject st = new JSONObject();
                st.put("active_input_profile", srcStatus.activeProfile != null ? srcStatus.activeProfile : JSONObject.NULL);
                st.put("actual_value", srcStatus.actualValue != null ? srcStatus.actualValue : JSONObject.NULL);
                st.put("is_auto_locked", srcStatus.isAutoLocked);
                st.put("has_dept_long_backup", srcStatus.hasDeptLongBackup);
                result.put("source_status", st);
            }
        }

        if (batchLedgerService != null) {
            ensureLegacySeeded(normalizedPeriod, storedSchoolYear, storedYear);
            batchLedgerService.appendBatchFieldsToDataResponse(
                    result, KPI_CODE, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG
            );
        }

        return result;
    }

    private void syncToKpiDataPoints(String schoolYear, int year, String periodCode,
                                     double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            if (sourcePrecedenceService != null) {
                kpiId = sourcePrecedenceService.resolveKpiId(KPI_CODE);
            }
            if (kpiId == null) {
                try {
                    kpiId = jdbcTemplate.queryForObject(
                            "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE UPPER(kpi_code) = 'T1.01' AND (is_deleted = 0 OR is_deleted IS NULL)",
                            Integer.class
                    );
                } catch (Exception ignore) {}
            }
            if (kpiId == null) {
                kpiId = 1;
            }

            Integer periodId = null;
            if (sourcePrecedenceService != null) {
                periodId = sourcePrecedenceService.resolvePeriodId(periodCode);
            }
            if (periodId == null) {
                String likeToken = (schoolYear != null && !schoolYear.isBlank())
                        ? ("%" + schoolYear + "%")
                        : ("%" + year + "%");
                try {
                    periodId = jdbcTemplate.queryForObject(
                            "SELECT TOP 1 period_id FROM dbo.timeline WHERE period = ? OR period LIKE ?",
                            Integer.class, periodCode, likeToken
                    );
                } catch (Exception ignore) {}
            }
            if (periodId == null) {
                try {
                    periodId = jdbcTemplate.queryForObject(
                            "SELECT TOP 1 period_id FROM dbo.timeline ORDER BY period_id DESC",
                            Integer.class
                    );
                } catch (Exception ignore) {}
            }
            if (periodId == null) periodId = 1;

            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 data_id, active_input_profile FROM dbo.kpi_data_points " +
                    "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                    kpiId, periodId
            );

            if (!existingRows.isEmpty()) {
                Map<String, Object> existing = existingRows.get(0);
                int dataId = ((Number) existing.get("data_id")).intValue();
                String activeProfile = existing.get("active_input_profile") != null
                        ? String.valueOf(existing.get("active_input_profile")) : "";
                if (KpiSourcePrecedenceService.PROFILE_ADMIN_SHORT.equalsIgnoreCase(activeProfile)) {
                    log.info("Sync skipped for KPI T1.01 v2 period {}: ADMIN_SHORT override is active.", periodCode);
                } else {
                    jdbcTemplate.update(
                            "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, " +
                            "entry_source = ?, active_input_profile = 'DEPT_LONG', updated_by_system = 'KpiT101V2Controller' " +
                            "WHERE data_id = ?",
                            actualValue, notes, entrySource, dataId
                    );
                }
            } else {
                jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_data_points " +
                        "(kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, active_input_profile, updated_by_system, is_auto_locked) " +
                        "VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'DEPT_LONG', 'KpiT101V2Controller', 1)",
                        kpiId, periodId, actualValue, notes, entrySource
                );
            }

            invalidateKpiCache();
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.01 v2 to kpi_data_points: {}", e.getMessage());
        }
    }

    private void invalidateKpiCache() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }
    }

    private Sheet findFirstDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            String norm = normalizeText(s.getSheetName());
            if (!norm.contains("huong") && !norm.contains("guide")) {
                return s;
            }
        }
        return wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : null;
    }

    private boolean hasCellValue(Row row, int col) {
        if (row == null || col < 0) return false;
        Cell cell = row.getCell(col);
        if (cell == null) return false;
        CellType type = cell.getCellType();
        if (type == CellType.BLANK) return false;
        if (type == CellType.STRING) return !cell.getStringCellValue().trim().isEmpty();
        return type == CellType.NUMERIC || type == CellType.FORMULA;
    }

    private String getCellString(Row row, int col, FormulaEvaluator evaluator) {
        if (row == null || col < 0) return "";
        Cell cell = row.getCell(col);
        if (cell == null) return "";
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA && evaluator != null) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null) return "";
                if (cv.getCellType() == CellType.STRING) return cv.getStringValue().trim();
                if (cv.getCellType() == CellType.NUMERIC) {
                    return String.valueOf((long) cv.getNumberValue());
                }
                return "";
            }
            if (type == CellType.STRING) return cell.getStringCellValue().trim();
            if (type == CellType.NUMERIC) return String.valueOf((long) cell.getNumericCellValue());
        } catch (Exception ignore) {}
        return "";
    }

    private Double getCellDouble(Row row, int col, FormulaEvaluator evaluator) {
        if (row == null || col < 0) return null;
        Cell cell = row.getCell(col);
        if (cell == null) return null;
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA && evaluator != null) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null) return null;
                if (cv.getCellType() == CellType.NUMERIC) return cv.getNumberValue();
                if (cv.getCellType() == CellType.STRING) return parseSafeDouble(cv.getStringValue());
                return null;
            }
            if (type == CellType.NUMERIC) return cell.getNumericCellValue();
            if (type == CellType.STRING) return parseSafeDouble(cell.getStringCellValue());
        } catch (Exception ignore) {}
        return null;
    }

    private Double parseSafeDouble(String s) {
        if (s == null) return null;
        String clean = s.trim().replace(",", "").replace(" ", "");
        if (clean.isEmpty()) return null;
        try {
            return Double.parseDouble(clean);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Double parseDoubleObj(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        return parseSafeDouble(String.valueOf(raw));
    }

    private int parseIntObj(Object raw, int fallback) {
        Integer v = parseIntObjNullable(raw);
        return v != null ? v : fallback;
    }

    private Integer parseIntObjNullable(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) return ((Number) raw).intValue();
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
