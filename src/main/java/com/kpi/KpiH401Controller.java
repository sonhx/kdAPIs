package com.kpi;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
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
 * KpiH401Controller - Combined REST endpoints for KPI H4.01 & KPI H4.06 (P. CT & CTSV)
 * - H4.01: "Tỷ lệ SV sử dụng dịch vụ tư vấn học tập" = SV sử dụng dịch vụ / tổng SV × 100%
 * - H4.06: "Tỷ lệ SV tham gia CLB học thuật – kỹ năng" = Số SV CLB / tổng SV × 100%
 * Both share the same denominator (tổng SV) and period cycle: Học kỳ (cycle_id = 6, e.g. TERM_2025-2026_HK1).
 */
@RestController
@RequestMapping({"/api/kpi/h401", "/kpi/h401", "/api/kpi/h406", "/kpi/h406"})
public class KpiH401Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiH401Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_h401_h406_tu_van_clb_sv.xlsx";
    private static final String TEMPLATE_H401_FILENAME = "mau_h401_tu_van_hoc_tap.xlsx";
    private static final String TEMPLATE_H406_FILENAME = "mau_h406_clb_hoc_thuat_ky_nang.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_h401_h406_student_support is managed via migration V56.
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
        if (kpiCode != null && kpiCode.trim().equalsIgnoreCase("H4.06")) {
            return "H4.06";
        }
        return "H4.01";
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/h401/template & /kpi/h406/template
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
            log.error("Error downloading H4.01/H4.06 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        return buildXlsxDownloadResponse(data, TEMPLATE_FILENAME);
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data, String filename) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    // -------------------------------------------------------------------------
    // 1b. GET /kpi/h401/template/separate & /kpi/h406/template/separate (qa-dashboard admin)
    // -------------------------------------------------------------------------
    @GetMapping("/template/separate")
    public ResponseEntity<byte[]> downloadSeparateTemplate(
            HttpServletRequest request,
            @RequestParam(value = "kpi_code", required = false) String kpiCode) {
        try {
            String uri = request != null && request.getRequestURI() != null ? request.getRequestURI().toLowerCase(Locale.ROOT) : "";
            boolean isH406 = "H4.06".equalsIgnoreCase(kpiCode) || uri.contains("/h406/");
            String targetFilename = isH406 ? TEMPLATE_H406_FILENAME : TEMPLATE_H401_FILENAME;
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + targetFilename,
                "public/templates/" + targetFilename
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    return buildXlsxDownloadResponse(data, targetFilename);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error downloading separate H4.01/H4.06 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] buildFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[][] semesters = {
                {"1", "HK1", "2024-2025"}, {"2", "HK2", "2024-2025"},
                {"3", "HK1", "2025-2026"}, {"4", "HK2", "2025-2026"}, {"5", "HK3", "2025-2026"},
                {"6", "HK1", "2026-2027"}, {"7", "HK2", "2026-2027"}, {"8", "HK3", "2026-2027"}
            };
            XSSFSheet sheet = wb.createSheet("H4.01_H4.06 - Tu van & CLB");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 5));
            sheet.createRow(0).createCell(0).setCellValue("KE KHAI DUNG CHUNG KPI H4.01 & H4.06 - TU VAN HOC TAP & CLB SV");
            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT", "Hoc ky", "Nam hoc", "Tong so SV",
                "SV su dung DV tu van hoc tap",
                "So SV tham gia CLB (H4.06)"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 0; i < semesters.length; i++) {
                int rIdx = 4 + i;
                Row r = sheet.createRow(rIdx);
                r.createCell(0).setCellValue(Integer.parseInt(semesters[i][0]));
                r.createCell(1).setCellValue(semesters[i][1]);
                r.createCell(2).setCellValue(semesters[i][2]);
            }

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                "HUONG DAN SU DUNG BIEU MAU DUNG CHUNG KPI H4.01 & H4.06 (P. CT & CTSV)",
                "1. Nhap Tong so SV, SV su dung DV tu van hoc tap (H4.01) va So SV tham gia CLB (H4.06) theo hoc ky.",
                "2. Tai len file Excel de he thong tu dong tinh ty le % va dong bo ca hai chi so."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/h401/upload & /kpi/h406/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "H4.01") String kpiCode,
            @RequestParam(value = "separate", defaultValue = "false") boolean separate,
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
        String activeKpi = normalizeKpiCode(kpiCode);
        String kpiLabel = separate ? activeKpi : "H4.01 & H4.06";
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String defaultFilename = separate
                    ? ("H4.06".equals(activeKpi) ? TEMPLATE_H406_FILENAME : TEMPLATE_H401_FILENAME)
                    : TEMPLATE_FILENAME;
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : defaultFilename;
            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();

            Map<String, StudentSupportRecord> parsedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho " + kpiLabel + ".");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                parseSheet(dataSheet, evaluator, parsedMap, validationErrors, separate ? activeKpi : null);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedMap.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel " + kpiLabel + ".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && !separate && parsedMap.size() == 1) {
                StudentSupportRecord rec = parsedMap.values().iterator().next();
                int primaryNum = rec.advisingStudents != null ? rec.advisingStudents : (rec.clubStudents != null ? rec.clubStudents : 0);
                double primaryRate = rec.advisingRate != null ? rec.advisingRate : (rec.clubRate != null ? rec.clubRate : 0.0);
                JSONObject mj = new JSONObject()
                    .put("total_students", rec.totalStudents)
                    .put("advising_students", rec.advisingStudents != null ? rec.advisingStudents : JSONObject.NULL)
                    .put("club_students", rec.clubStudents != null ? rec.clubStudents : JSONObject.NULL);
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "H4.01"; incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.semester + " (" + rec.schoolYear + ")";
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) primaryNum; incoming.denominator = (double) rec.totalStudents;
                incoming.sharedDenominator = sharedDenominator; incoming.computedValue = primaryRate; incoming.rowCount = 1;
                incoming.metricsJson = mj.toString();
                incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName; incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes); incoming.notes = rec.notes;
                incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%", () -> ensureLegacySeededH401(rec.periodCode),
                    committed -> recomputeH401FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode, activeKpi));
            }

            String lastPeriodCode = null;
            for (StudentSupportRecord rec : parsedMap.values()) {
                rec.fileName = originalFilename;
                rec.batchId = batchId;
                upsertRecord(rec, "EXCEL_UPLOAD", uploadedBy, !separate, separate);
                syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", originalFilename);
                lastPeriodCode = rec.periodCode;
            }

            invalidateKpiCache();

            String targetPeriod = normalizePeriod(period, lastPeriodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod, activeKpi);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI " + kpiLabel + " thành công (" + parsedMap.size() + " học kỳ).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing H4.01/H4.06 Excel upload", e);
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
            if (name.contains("h4.01") || name.contains("h401") || name.contains("h4.06") || name.contains("h406") || name.contains("tu van") || name.contains("clb")) {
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
                            Map<String, StudentSupportRecord> parsedMap, List<String> errors, String expectedKpiCode) {
        int headerRowIdx = -1;
        int colStt = 0, colSem = 1, colYear = 2, colTotal = -1, colAdvising = -1, colClub = -1, colNotes = -1;

        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String text = getCellString(row.getCell(c), evaluator).toLowerCase();
                if (text.contains("học kỳ") || text.contains("hoc ky")) {
                    headerRowIdx = r;
                    break;
                }
            }
            if (headerRowIdx >= 0) {
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("học kỳ") || h.contains("hoc ky")) colSem = c;
                    else if (h.contains("năm học") || h.contains("nam hoc")) colYear = c;
                    else if (h.contains("tổng") || h.contains("tong")) colTotal = c;
                    else if (h.contains("tư vấn") || h.contains("tu van") || (h.contains("h4.01") && !h.contains("tỷ lệ") && !h.contains("ty le"))) colAdvising = c;
                    else if (h.contains("clb") || (h.contains("h4.06") && !h.contains("tỷ lệ") && !h.contains("ty le"))) colClub = c;
                    else if (h.contains("ghi chú") || h.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3;
            colTotal = 3;
            colAdvising = 4;
            colClub = 6;
        }

        if ("H4.01".equalsIgnoreCase(expectedKpiCode) && colAdvising < 0) {
            errors.add("Tệp Excel không chứa cột \"SV sử dụng DV tư vấn học tập (H4.01)\". Vui lòng sử dụng đúng file mẫu H4.01.");
            return;
        }
        if ("H4.06".equalsIgnoreCase(expectedKpiCode) && colClub < 0) {
            errors.add("Tệp Excel không chứa cột \"Số SV tham gia CLB học thuật – kỹ năng (H4.06)\". Vui lòng sử dụng đúng file mẫu H4.06.");
            return;
        }

        int order = 0;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String semRaw = getCellString(row.getCell(colSem), evaluator);
            String yearRaw = getCellString(row.getCell(colYear), evaluator);
            if (semRaw.toLowerCase().startsWith("ghi chú") || yearRaw.toLowerCase().startsWith("ghi chú")) {
                break;
            }

            Integer total = colTotal >= 0 ? parseNonNegativeInt(row.getCell(colTotal), evaluator) : null;
            Integer advising = colAdvising >= 0 ? parseNonNegativeInt(row.getCell(colAdvising), evaluator) : null;
            Integer club = colClub >= 0 ? parseNonNegativeInt(row.getCell(colClub), evaluator) : null;
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if ("H4.01".equalsIgnoreCase(expectedKpiCode)) {
                club = null;
            } else if ("H4.06".equalsIgnoreCase(expectedKpiCode)) {
                advising = null;
            }

            if (total == null && advising == null && club == null) {
                continue;
            }

            String sem = normalizeSemester(semRaw);
            String sy = normalizeSchoolYear(yearRaw);
            if (sem == null) {
                errors.add("Dòng " + (r + 1) + ": Học kỳ (\"" + semRaw + "\") không hợp lệ. Vui lòng chọn HK1, HK2 hoặc HK3.");
                continue;
            }
            if (sy == null) {
                errors.add("Dòng " + (r + 1) + ": Năm học (\"" + yearRaw + "\") không đúng định dạng YYYY-YYYY.");
                continue;
            }

            String label = sem + " (" + sy + ")";
            if (total == null || total <= 0) {
                errors.add(label + ": Tổng số SV phải lớn hơn 0.");
                continue;
            }
            if (advising == null && club == null) {
                if ("H4.01".equalsIgnoreCase(expectedKpiCode)) {
                    errors.add(label + ": Vui lòng nhập số SV sử dụng dịch vụ tư vấn học tập (H4.01).");
                } else if ("H4.06".equalsIgnoreCase(expectedKpiCode)) {
                    errors.add(label + ": Vui lòng nhập số SV tham gia CLB học thuật – kỹ năng (H4.06).");
                } else {
                    errors.add(label + ": Cần nhập ít nhất một chỉ số (SV tư vấn học tập H4.01 hoặc SV tham gia CLB H4.06).");
                }
                continue;
            }
            if (advising != null && (advising < 0 || advising > total)) {
                errors.add(label + ": Số SV tư vấn học tập (" + advising + ") không được lớn hơn Tổng số SV (" + total + ").");
                continue;
            }
            if (club != null && (club < 0 || club > total)) {
                errors.add(label + ": Số SV tham gia CLB (" + club + ") không được lớn hơn Tổng số SV (" + total + ").");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);
            String periodCode = "TERM_" + sy + "_" + sem;

            StudentSupportRecord rec = new StudentSupportRecord();
            rec.rowOrder = stt != null && stt > 0 ? stt : order;
            rec.periodCode = periodCode;
            rec.semester = sem;
            rec.schoolYear = sy;
            rec.totalStudents = total;
            if (advising != null) {
                rec.advisingStudents = advising;
                rec.advisingRate = Math.round(((double) advising / total) * 10000.0) / 100.0;
            }
            if (club != null) {
                rec.clubStudents = club;
                rec.clubRate = Math.round(((double) club / total) * 10000.0) / 100.0;
            }
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/h401/save & /kpi/h406/save (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping("/save")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String activeKpi = normalizeKpiCode(payload.optString("kpi_code", "H4.01"));
            boolean separate = payload.optBoolean("separate", false);
            String kpiLabel = separate ? activeKpi : "H4.01 & H4.06";
            String periodCode = normalizePeriod(payload.optString("period", ""), null);
            String[] semYear = extractSemesterAndYear(periodCode);
            String semester = semYear[0];
            String schoolYear = semYear[1];

            Integer totalStudents = payload.has("total_students") && !payload.isNull("total_students") && !payload.optString("total_students").isBlank()
                    ? payload.optInt("total_students", -1) : null;
            Integer advisingStudents = payload.has("advising_students") && !payload.isNull("advising_students") && !payload.optString("advising_students").isBlank()
                    ? payload.optInt("advising_students", -1) : null;
            Integer clubStudents = payload.has("club_students") && !payload.isNull("club_students") && !payload.optString("club_students").isBlank()
                    ? payload.optInt("club_students", -1) : null;

            if (separate) {
                if ("H4.01".equals(activeKpi)) {
                    clubStudents = null;
                } else if ("H4.06".equals(activeKpi)) {
                    advisingStudents = null;
                }
            }

            if (totalStudents == null || totalStudents <= 0) {
                res.put("status", "ERROR");
                res.put("message", "Tổng số SV phải là số nguyên lớn hơn 0.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (advisingStudents == null && clubStudents == null) {
                res.put("status", "ERROR");
                if (separate && "H4.01".equals(activeKpi)) {
                    res.put("message", "Vui lòng nhập số liệu SV sử dụng dịch vụ tư vấn học tập (H4.01).");
                } else if (separate && "H4.06".equals(activeKpi)) {
                    res.put("message", "Vui lòng nhập số liệu SV tham gia CLB học thuật – kỹ năng (H4.06).");
                } else {
                    res.put("message", "Vui lòng nhập ít nhất số liệu cho H4.01 (tư vấn học tập) hoặc H4.06 (CLB học thuật – kỹ năng).");
                }
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (advisingStudents != null && (advisingStudents < 0 || advisingStudents > totalStudents)) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu H4.01 không hợp lệ: 0 ≤ SV sử dụng dịch vụ tư vấn học tập ≤ Tổng số SV.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (clubStudents != null && (clubStudents < 0 || clubStudents > totalStudents)) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu H4.06 không hợp lệ: 0 ≤ Số SV tham gia CLB ≤ Tổng số SV.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            StudentSupportRecord rec = new StudentSupportRecord();
            rec.periodCode = periodCode;
            rec.semester = semester;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.totalStudents = totalStudents;
            if (advisingStudents != null) {
                rec.advisingStudents = advisingStudents;
                rec.advisingRate = Math.round(((double) advisingStudents / totalStudents) * 10000.0) / 100.0;
            }
            if (clubStudents != null) {
                rec.clubStudents = clubStudents;
                rec.clubRate = Math.round(((double) clubStudents / totalStudents) * 10000.0) / 100.0;
            }
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy, !separate, separate);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode, activeKpi);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu " + kpiLabel + " thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual H4.01/H4.06 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu H4.01 & H4.06: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/h401/data & /kpi/h406/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "H4.01") String kpiCode) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            String activeKpi = normalizeKpiCode(kpiCode);
            JSONObject response = buildDataResponse(normalizedPeriod, activeKpi);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching H4.01/H4.06 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu H4.01/H4.06: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/h401/data & /kpi/h406/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "H4.01") String kpiCode,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            String activeKpi = normalizeKpiCode(kpiCode);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches("H4.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededH401(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod, activeKpi));
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?", normalizedPeriod);
            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting H4.01/H4.06 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu H4.01/H4.06: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchH401(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "kpi_code", defaultValue = "H4.01") String kpiCode,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        String activeKpi = normalizeKpiCode(kpiCode);
        return batchLedgerService.executeDeleteSingleBatch("H4.01", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededH401(p),
            outcome -> recomputeH401FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p, activeKpi));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchH401(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        String activeKpi = normalizeKpiCode(body != null && body.get("kpi_code") != null ? String.valueOf(body.get("kpi_code")) : "H4.01");
        return batchLedgerService.executeRenameBatch("H4.01", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p, activeKpi));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchH401(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        String activeKpi = normalizeKpiCode(body != null && body.get("kpi_code") != null ? String.valueOf(body.get("kpi_code")) : "H4.01");
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("H4.01", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeH401FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p, activeKpi));
    }

    private void ensureLegacySeededH401(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, semester, school_year, total_students, advising_students, advising_rate, club_students, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_h401_h406_student_support WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int adv = r.get("advising_students") instanceof Number ? ((Number) r.get("advising_students")).intValue() : 0;
            int tot = r.get("total_students") instanceof Number ? ((Number) r.get("total_students")).intValue() : 0;
            double rate = r.get("advising_rate") instanceof Number ? ((Number) r.get("advising_rate")).doubleValue() : 0.0;
            String label = Objects.toString(r.get("semester"), "HK1") + " (" + Objects.toString(r.get("school_year"), "") + ")";
            batchLedgerService.ensureLegacyRosterSeeded("H4.01", periodCode, label,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_H401_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) adv, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
            JSONObject mj = new JSONObject()
                .put("total_students", tot)
                .put("advising_students", r.get("advising_students") != null ? ((Number) r.get("advising_students")).intValue() : JSONObject.NULL)
                .put("club_students", r.get("club_students") != null ? ((Number) r.get("club_students")).intValue() : JSONObject.NULL);
            jdbcTemplate.update("UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'H4.01' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                mj.toString(), periodCode);
        } catch (Exception e) { log.debug("ensureLegacySeededH401 notice: {}", e.getMessage()); }
    }

    private void recomputeH401FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.denominator == null || agg.denominator <= 0) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        int totalStudents = (int) Math.round(agg.denominator);
        int sumAdv = 0, sumClub = 0; boolean hasAdv = false, hasClub = false;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try {
                    JSONObject mj = new JSONObject(b.metricsJson);
                    if (mj.has("advising_students") && !mj.isNull("advising_students")) { sumAdv += mj.optInt("advising_students", 0); hasAdv = true; }
                    if (mj.has("club_students") && !mj.isNull("club_students")) { sumClub += mj.optInt("club_students", 0); hasClub = true; }
                } catch (Exception ignore) {}
            }
        }
        String[] semYear = extractSemesterAndYear(periodCode);
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        StudentSupportRecord rec = new StudentSupportRecord();
        rec.periodCode = periodCode; rec.semester = semYear[0]; rec.schoolYear = semYear[1]; rec.rowOrder = 1;
        rec.totalStudents = totalStudents;
        if (hasAdv) { rec.advisingStudents = sumAdv; rec.advisingRate = Math.round(((double) sumAdv / totalStudents) * 10000.0) / 100.0; }
        else if (agg.numerator != null) { rec.advisingStudents = (int) Math.round(agg.numerator); rec.advisingRate = agg.computedValue; }
        if (hasClub) { rec.clubStudents = sumClub; rec.clubRate = Math.round(((double) sumClub / totalStudents) * 10000.0) / 100.0; }
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt (%d tổng SV).", activeBatches.size(), totalStudents)
            : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update("DELETE FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?", periodCode);
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId, false, false);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(StudentSupportRecord rec, String sourceMode, Integer uploadedBy, boolean preserveOtherSide, boolean separateMode) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id, total_students, advising_students, advising_rate, club_students, club_rate " +
            "FROM dbo.kpi_h401_h406_student_support WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            Map<String, Object> old = existing.get(0);
            if (!separateMode && preserveOtherSide && rec.totalStudents != null && rec.totalStudents > 0) {
                if (rec.advisingStudents == null && old.get("advising_students") != null) {
                    int prevAdv = ((Number) old.get("advising_students")).intValue();
                    if (prevAdv <= rec.totalStudents) {
                        rec.advisingStudents = prevAdv;
                        rec.advisingRate = Math.round(((double) prevAdv / rec.totalStudents) * 10000.0) / 100.0;
                    }
                }
                if (rec.clubStudents == null && old.get("club_students") != null) {
                    int prevClub = ((Number) old.get("club_students")).intValue();
                    if (prevClub <= rec.totalStudents) {
                        rec.clubStudents = prevClub;
                        rec.clubRate = Math.round(((double) prevClub / rec.totalStudents) * 10000.0) / 100.0;
                    }
                }
            }
            long id = ((Number) old.get("id")).longValue();
            String updateSql = separateMode
                ? "UPDATE dbo.kpi_h401_h406_student_support SET " +
                  "semester = ?, school_year = ?, row_order = ?, " +
                  "total_students = ?, " +
                  "advising_students = COALESCE(?, advising_students), " +
                  "advising_rate = COALESCE(?, advising_rate), " +
                  "club_students = COALESCE(?, club_students), " +
                  "club_rate = COALESCE(?, club_rate), " +
                  "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                  "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                  "WHERE id = ?"
                : "UPDATE dbo.kpi_h401_h406_student_support SET " +
                  "semester = ?, school_year = ?, row_order = ?, " +
                  "total_students = ?, advising_students = ?, advising_rate = ?, " +
                  "club_students = ?, club_rate = ?, " +
                  "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                  "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                  "WHERE id = ?";
            jdbcTemplate.update(
                updateSql,
                ps -> {
                    ps.setString(1, rec.semester);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.totalStudents);
                    setNullableInt(ps, 5, rec.advisingStudents);
                    setNullableDecimal(ps, 6, rec.advisingRate);
                    setNullableInt(ps, 7, rec.clubStudents);
                    setNullableDecimal(ps, 8, rec.clubRate);
                    ps.setString(9, sourceMode);
                    ps.setString(10, rec.notes != null ? rec.notes : "");
                    ps.setString(11, rec.fileName);
                    setNullableInt(ps, 12, uploadedBy);
                    ps.setString(13, rec.batchId);
                    ps.setLong(14, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_h401_h406_student_support " +
                "(period_code, semester, school_year, row_order, " +
                "total_students, advising_students, advising_rate, club_students, club_rate, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.semester);
                    ps.setString(3, rec.schoolYear);
                    ps.setInt(4, rec.rowOrder);
                    setNullableInt(ps, 5, rec.totalStudents);
                    setNullableInt(ps, 6, rec.advisingStudents);
                    setNullableDecimal(ps, 7, rec.advisingRate);
                    setNullableInt(ps, 8, rec.clubStudents);
                    setNullableDecimal(ps, 9, rec.clubRate);
                    ps.setString(10, sourceMode);
                    ps.setString(11, rec.notes != null ? rec.notes : "");
                    ps.setString(12, rec.fileName);
                    setNullableInt(ps, 13, uploadedBy);
                    ps.setString(14, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(StudentSupportRecord rec, String entrySource, String fileName) {
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        if (rec.advisingRate != null && rec.totalStudents != null && rec.advisingStudents != null) {
            String note = String.format(
                "%s%s (%s) có %,d / %,d SV sử dụng dịch vụ tư vấn học tập → Tỷ lệ H4.01: %.2f%%.",
                prefix, rec.semester, rec.schoolYear, rec.advisingStudents, rec.totalStudents, rec.advisingRate
            );
            syncToKpiDataPoints("H4.01", rec.periodCode, rec.advisingRate, note, entrySource);
        }
        if (rec.clubRate != null && rec.totalStudents != null && rec.clubStudents != null) {
            String note = String.format(
                "%s%s (%s) có %,d / %,d SV tham gia CLB học thuật – kỹ năng → Tỷ lệ H4.06: %.2f%%.",
                prefix, rec.semester, rec.schoolYear, rec.clubStudents, rec.totalStudents, rec.clubRate
            );
            syncToKpiDataPoints("H4.06", rec.periodCode, rec.clubRate, note, entrySource);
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
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiH401Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiH401Controller', 1)",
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
            "total_students, advising_students, advising_rate, club_students, club_rate, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_h401_h406_student_support ORDER BY school_year ASC, semester ASC"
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
            jo.put("semester", Objects.toString(row.get("semester"), ""));
            jo.put("school_year", Objects.toString(row.get("school_year"), ""));
            jo.put("row_order", row.get("row_order"));

            putNullableInt(jo, "total_students", row.get("total_students"));
            putNullableInt(jo, "advising_students", row.get("advising_students"));
            putNullableDouble(jo, "advising_rate", row.get("advising_rate"));
            putNullableInt(jo, "club_students", row.get("club_students"));
            putNullableDouble(jo, "club_rate", row.get("club_rate"));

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
            Object h401Rate = selected.opt("advising_rate");
            Object h406Rate = selected.opt("club_rate");
            Object activeRate = "H4.06".equals(activeKpi) ? h406Rate : h401Rate;

            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_h401_rate", h401Rate != null ? h401Rate : JSONObject.NULL);
            res.put("active_h406_rate", h406Rate != null ? h406Rate : JSONObject.NULL);
            res.put("active_rate", activeRate != null ? activeRate : JSONObject.NULL);

            String fileSrc = selected.optString("file_name", "Excel");
            if ("H4.06".equals(activeKpi) && selected.opt("club_rate") != JSONObject.NULL) {
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: %s (%s) có %,d / %,d SV tham gia CLB học thuật – kỹ năng → Tỷ lệ H4.06: %.2f%%.",
                    fileSrc, selected.getString("semester"), selected.getString("school_year"),
                    selected.optInt("club_students", 0), selected.optInt("total_students", 0),
                    selected.optDouble("club_rate", 0.0)
                ));
            } else if ("H4.01".equals(activeKpi) && selected.opt("advising_rate") != JSONObject.NULL) {
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: %s (%s) có %,d / %,d SV sử dụng dịch vụ tư vấn học tập → Tỷ lệ H4.01: %.2f%%.",
                    fileSrc, selected.getString("semester"), selected.getString("school_year"),
                    selected.optInt("advising_students", 0), selected.optInt("total_students", 0),
                    selected.optDouble("advising_rate", 0.0)
                ));
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededH401(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "H4.01", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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

    private static class StudentSupportRecord {
        int rowOrder;
        String periodCode;
        String semester;
        String schoolYear;
        Integer totalStudents;
        Integer advisingStudents;
        Double advisingRate;
        Integer clubStudents;
        Double clubRate;
        String notes;
        String fileName;
        String batchId;
    }
}
