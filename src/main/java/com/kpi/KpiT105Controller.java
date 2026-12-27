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
import org.springframework.jdbc.core.SqlParameterValue;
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
 * KpiT105Controller - Standalone REST endpoints for KPI T1.05 (Phòng Giáo vụ)
 * - T1.05: "Tỷ lệ SV thôi học, bảo lưu" = Số SV thôi học, bảo lưu / Tổng SV đầu năm × 100%
 * Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 */
@RestController
@RequestMapping({"/api/kpi/t105", "/kpi/t105"})
public class KpiT105Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT105Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t105_sv_thoi_hoc_bao_luu.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_t105_dropout_data is managed via migration V89.
    }

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    private static final Pattern SCHOOL_YEAR_PATTERN = Pattern.compile("(20\\d{2}|19\\d{2})\\s*[-–_/]\\s*(20\\d{2}|19\\d{2})");

    private String getDefaultPtitSchoolYear() {
        LocalDate now = LocalDate.now();
        int year = now.getYear();
        return now.getMonthValue() >= 9 ? (year + "-" + (year + 1)) : ((year - 1) + "-" + year);
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        Matcher m = SCHOOL_YEAR_PATTERN.matcher(raw.trim());
        if (!m.find()) return null;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        if (y2 != y1 + 1) return null;
        return y1 + "-" + y2;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            return period.trim().toUpperCase(Locale.ROOT);
        }
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
        }
        return "SCHOOLYEAR_" + getDefaultPtitSchoolYear();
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
    // 1. GET /kpi/t105/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(@RequestParam(value = "period", required = false) String period) {
        try {
            String targetSchoolYear = normalizeSchoolYear(period);
            if (targetSchoolYear == null) {
                targetSchoolYear = getDefaultPtitSchoolYear();
            }

            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] rawData = Files.readAllBytes(Paths.get(p));
                    byte[] adaptedData = adaptTemplateToSingleSchoolYear(rawData, targetSchoolYear);
                    return buildXlsxDownloadResponse(adaptedData);
                }
            }
            byte[] dynamicData = buildFallbackWorkbook(targetSchoolYear);
            return buildXlsxDownloadResponse(dynamicData);
        } catch (Exception e) {
            log.error("Error downloading T1.05 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private boolean isNoteOrTotalRow(String normalizedFirstCell) {
        if (normalizedFirstCell == null || normalizedFirstCell.isEmpty()) return false;
        return normalizedFirstCell.startsWith("ghi chu")
                || normalizedFirstCell.startsWith("luu y")
                || normalizedFirstCell.startsWith("huong dan")
                || normalizedFirstCell.startsWith("tong");
    }

    private byte[] adaptTemplateToSingleSchoolYear(byte[] rawBytes, String targetSchoolYear) {
        try (Workbook wb = WorkbookFactory.create(new java.io.ByteArrayInputStream(rawBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = findDataSheet(wb);
            if (sheet != null) {
                FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
                int headerRowIdx = 3;
                int colStt = -1;
                int colYear = 0;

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
                        } else if (text.contains("thoi hoc") || text.contains("bao luu") || text.contains("dau nam")) {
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

                int firstDataRowIdx = headerRowIdx + 1;
                Row row1 = sheet.getRow(firstDataRowIdx);
                if (row1 == null) {
                    row1 = sheet.createRow(firstDataRowIdx);
                }
                if (colStt >= 0 && colStt != colYear) {
                    Cell sttCell = row1.getCell(colStt);
                    if (sttCell == null) sttCell = row1.createCell(colStt);
                    KpiTemplateProfileHelper.setCellNumericSafely(sttCell, 1);
                }

                Cell yearCell = row1.getCell(colYear);
                if (yearCell == null) yearCell = row1.createCell(colYear);
                KpiTemplateProfileHelper.setCellStringSafely(yearCell, targetSchoolYear);

                int lastCycleRowIdx = firstDataRowIdx;
                for (int r = firstDataRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                    Row row = sheet.getRow(r);
                    if (row == null) break;
                    String firstCol = normalizeText(getCellString(row.getCell(0), evaluator));
                    if (isNoteOrTotalRow(firstCol)) break;
                    String yrVal = getCellString(row.getCell(colYear), evaluator);
                    if (normalizeSchoolYear(yrVal) != null) {
                        lastCycleRowIdx = r;
                    } else {
                        break;
                    }
                }

                if (lastCycleRowIdx > firstDataRowIdx) {
                    int deleteCount = lastCycleRowIdx - firstDataRowIdx;
                    int lastRowNum = sheet.getLastRowNum();

                    List<CellRangeAddress> shiftedMerges = new ArrayList<>();
                    for (int i = sheet.getNumMergedRegions() - 1; i >= 0; i--) {
                        CellRangeAddress region = sheet.getMergedRegion(i);
                        if (region.getFirstRow() > firstDataRowIdx) {
                            sheet.removeMergedRegion(i);
                            if (region.getFirstRow() > lastCycleRowIdx) {
                                shiftedMerges.add(new CellRangeAddress(
                                        region.getFirstRow() - deleteCount,
                                        region.getLastRow() - deleteCount,
                                        region.getFirstColumn(),
                                        region.getLastColumn()
                                ));
                            }
                        }
                    }

                    for (int r = firstDataRowIdx + 1; r <= lastCycleRowIdx; r++) {
                        Row toRemove = sheet.getRow(r);
                        if (toRemove != null) {
                            sheet.removeRow(toRemove);
                        }
                    }

                    if (lastCycleRowIdx < lastRowNum) {
                        sheet.shiftRows(lastCycleRowIdx + 1, lastRowNum, -deleteCount, true, false);
                    }

                    for (CellRangeAddress shifted : shiftedMerges) {
                        sheet.addMergedRegion(shifted);
                    }
                }
            }
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.warn("Could not adapt T1.05 template to single school year {}; serving raw bytes: {}", targetSchoolYear, e.getMessage());
            return rawBytes;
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
            XSSFSheet sheet = wb.createSheet("T1.05 - Thoi hoc bao luu");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HOC VIEN CONG NGHE BUU CHINH VIEN THONG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0).setCellValue("Bieu mau nhap lieu KPI T1.05 - TY LE SV THOI HOC, BAO LUU");

            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT", "Năm học", "Số SV thôi học, bảo lưu",
                "Tổng SV đầu năm"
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
                "HUONG DAN SU DUNG BIEU MAU KPI T1.05 (P. GIAO VU - CHU KY NAM HOC)",
                "1. Cong thuc: (So SV thoi hoc, bao luu / Tong SV dau nam) * 100%.",
                "2. Quy tac ky bao cao (Chinh sach 1A): Moi tep Excel chi duoc khai bao dung 1 nam hoc khop voi ky dang chon tren the KPI.",
                "3. Nhap day du ca 2 cot: So SV thoi hoc, bao luu va Tong SV dau nam (> 0), khong them dong nam hoc khac.",
                "4. Tai len file Excel de he thong tu dong tinh ty le % va dong bo KPI T1.05."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t105/upload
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
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
            String lowerName = originalFilename.toLowerCase(Locale.ROOT);
            if (!lowerName.endsWith(".xlsx") && !lowerName.endsWith(".xls")) {
                result.put("status", "ERROR");
                result.put("message", "Chỉ hỗ trợ định dạng tệp Excel (.xlsx hoặc .xls).");
                return ResponseEntity.badRequest().body(result.toString());
            }
            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();

            Map<String, SummaryRecord> parsedMap = new LinkedHashMap<>();
            Set<String> discoveredCycles = new LinkedHashSet<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI T1.05.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                parseSheet(dataSheet, evaluator, parsedMap, discoveredCycles, validationErrors);
            }

            // Enforce Policy 1A FIRST: check every cycle row present in the file against the KPI card's selected period
            String discoveredMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, discoveredCycles);
            if (discoveredMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", discoveredMismatchErr);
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
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI T1.05.");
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
                incoming.kpiCode = "T1.05";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.schoolYear;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) rec.dropoutSuspendedStudents;
                incoming.denominator = (double) rec.initialStudents;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rec.dropoutRate;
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
                    () -> ensureLegacySeededT105(rec.periodCode),
                    committed -> recomputeT105FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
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
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.05 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing T1.05 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("t1.05") || norm.contains("t105") || norm.contains("thoi hoc") || norm.contains("bao luu") || norm.contains("tong hop")) {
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
                            Map<String, SummaryRecord> parsedMap,
                            Set<String> discoveredCycles,
                            List<String> errors) {
        int headerRowIdx = -1;
        int colStt = 0, colYear = 1, colDropout = 2, colInitial = 3, colNotes = -1;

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
                } else if (text.contains("thoi hoc") || text.contains("bao luu") || text.contains("dau nam")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam hoc")) colYear = c;
                    else if (h.contains("dau nam") && !h.contains("ty le") && !h.contains("%")) colInitial = c;
                    else if ((h.contains("thoi hoc") || h.contains("bao luu")) && !h.contains("ty le") && !h.contains("%")) colDropout = c;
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
            if (isNoteOrTotalRow(firstCol)) break;

            String yearRaw = getCellString(row.getCell(colYear), evaluator).trim();
            String dropoutRaw = getCellString(row.getCell(colDropout), evaluator).trim();
            String initialRaw = getCellString(row.getCell(colInitial), evaluator).trim();

            if (yearRaw.isEmpty() && dropoutRaw.isEmpty() && initialRaw.isEmpty()) {
                continue;
            }

            if (yearRaw.isEmpty()) {
                errors.add("Dòng " + (r + 1) + ": Thiếu thông tin Năm học.");
                continue;
            }

            String canonical = KpiPeriodValidationHelper.canonicalKey(yearRaw);
            if (canonical.startsWith("TERM:") || canonical.startsWith("QUARTER:")
                    || canonical.startsWith("MONTH:") || canonical.startsWith("YEAR:")) {
                discoveredCycles.add(yearRaw);
                continue;
            }

            String sy = normalizeSchoolYear(yearRaw);
            if (!canonical.startsWith("SY:") || sy == null) {
                errors.add("Dòng " + (r + 1) + ": Năm học \"" + yearRaw + "\" không hợp lệ (cần đúng định dạng YYYY-YYYY, ví dụ 2025-2026).");
                continue;
            }

            String periodCode = "SCHOOLYEAR_" + sy;
            // Always record discovered school year even if value cells are blank,
            // so extra rows from legacy multi-year templates are rejected.
            discoveredCycles.add(periodCode);

            if (dropoutRaw.isEmpty() && initialRaw.isEmpty()) {
                continue;
            }

            Integer dropoutStudents = parseNonNegativeInt(row.getCell(colDropout), evaluator);
            Integer initialStudents = parseNonNegativeInt(row.getCell(colInitial), evaluator);
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            String label = "Năm học " + sy;
            if (initialStudents == null || initialStudents <= 0) {
                errors.add(label + ": Vui lòng nhập Tổng SV đầu năm hợp lệ (> 0).");
                continue;
            }
            if (dropoutStudents == null || dropoutStudents < 0 || dropoutStudents > initialStudents) {
                errors.add(label + ": Số SV thôi học, bảo lưu không hợp lệ (0 ≤ Số SV thôi học, bảo lưu ≤ Tổng SV đầu năm [" + initialStudents + "]).");
                continue;
            }

            if (parsedMap.containsKey(periodCode)) {
                errors.add(label + ": Tệp Excel có nhiều dòng trùng lặp. Vui lòng chỉ giữ lại 1 dòng duy nhất.");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);

            SummaryRecord rec = new SummaryRecord();
            rec.rowOrder = (stt != null && stt > 0) ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = sy;
            rec.dropoutSuspendedStudents = dropoutStudents;
            rec.initialStudents = initialStudents;
            rec.dropoutRate = Math.round(((double) dropoutStudents / initialStudents) * 10000.0) / 100.0;
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/t105/save (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String rawPeriod = payload.optString("period", "");
            String rawSchoolYear = payload.optString("school_year", "").trim();
            if (!rawSchoolYear.isEmpty()) {
                String syFromBody = normalizeSchoolYear(rawSchoolYear);
                String bodyCanonical = KpiPeriodValidationHelper.canonicalKey(rawSchoolYear);
                if (syFromBody == null || !bodyCanonical.startsWith("SY:")) {
                    res.put("status", "ERROR");
                    res.put("message", "Năm học \"" + rawSchoolYear + "\" không hợp lệ (cần đúng định dạng YYYY-YYYY, ví dụ 2025-2026).");
                    return ResponseEntity.badRequest().body(res.toString());
                }
                String mismatchErr = KpiPeriodValidationHelper.validateSingleCycle(rawPeriod, List.of("SCHOOLYEAR_" + syFromBody));
                if (mismatchErr != null) {
                    res.put("status", "ERROR");
                    res.put("message", mismatchErr);
                    return ResponseEntity.badRequest().body(res.toString());
                }
            }
            String periodCode = normalizePeriod(rawPeriod, rawSchoolYear.isEmpty() ? null : ("SCHOOLYEAR_" + normalizeSchoolYear(rawSchoolYear)));
            String sy = normalizeSchoolYear(periodCode);
            String schoolYear = sy != null ? sy : getDefaultPtitSchoolYear();

            Integer initialStudents = payload.has("initial_students") && !payload.isNull("initial_students") && !payload.optString("initial_students").isBlank()
                    ? payload.optInt("initial_students", -1) : null;
            Integer dropoutStudents = payload.has("dropout_suspended_students") && !payload.isNull("dropout_suspended_students") && !payload.optString("dropout_suspended_students").isBlank()
                    ? payload.optInt("dropout_suspended_students", -1) : null;

            if (initialStudents == null || initialStudents <= 0 || dropoutStudents == null || dropoutStudents < 0 || dropoutStudents > initialStudents) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu T1.05 không hợp lệ: Tổng SV đầu năm > 0 và 0 ≤ Số SV thôi học, bảo lưu ≤ Tổng SV đầu năm.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            SummaryRecord rec = new SummaryRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.dropoutSuspendedStudents = dropoutStudents;
            rec.initialStudents = initialStudents;
            rec.dropoutRate = Math.round(((double) dropoutStudents / initialStudents) * 10000.0) / 100.0;
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI T1.05 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual T1.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu T1.05: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/t105/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching T1.05 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/t105/data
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
                    "T1.05", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    () -> ensureLegacySeededT105(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_t105_dropout_data WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod)
                );
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_t105_dropout_data WHERE period_code = ?", normalizedPeriod);
            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting T1.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu T1.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchT105(
            @PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch(
            "T1.05", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededT105(p),
            outcome -> recomputeT105FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildDataResponse(p)
        );
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchT105(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("T1.05", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchT105(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch(
            "T1.05", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeT105FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildDataResponse(p)
        );
    }

    private void ensureLegacySeededT105(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, initial_students, dropout_suspended_students, dropout_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_t105_dropout_data WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int init = r.get("initial_students") instanceof Number ? ((Number) r.get("initial_students")).intValue() : 0;
            int drop = r.get("dropout_suspended_students") instanceof Number ? ((Number) r.get("dropout_suspended_students")).intValue() : 0;
            double rate = r.get("dropout_rate") instanceof Number ? ((Number) r.get("dropout_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                "T1.05", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_T105_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) drop, (double) init, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) { log.debug("ensureLegacySeededT105 notice: {}", e.getMessage()); }
    }

    private void recomputeT105FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t105_dropout_data WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        SummaryRecord rec = new SummaryRecord();
        rec.periodCode = periodCode;
        rec.schoolYear = sy != null ? sy : getDefaultPtitSchoolYear();
        rec.rowOrder = 1;
        rec.dropoutSuspendedStudents = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        rec.initialStudents = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        rec.dropoutRate = agg.computedValue;
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %,d / %,d SV thôi học, bảo lưu (%.2f%%).", activeBatches.size(), rec.dropoutSuspendedStudents, rec.initialStudents, rec.dropoutRate)
            : (latest.notes != null ? latest.notes : "");
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_t105_dropout_data WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_t105_dropout_data SET " +
                "school_year = ?, row_order = ?, initial_students = ?, dropout_suspended_students = ?, dropout_rate = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    ps.setInt(3, rec.initialStudents);
                    ps.setInt(4, rec.dropoutSuspendedStudents);
                    setNullableDecimal(ps, 5, rec.dropoutRate);
                    ps.setString(6, sourceMode);
                    ps.setNString(7, rec.notes != null ? rec.notes : "");
                    ps.setNString(8, rec.fileName);
                    setNullableInt(ps, 9, uploadedBy);
                    ps.setString(10, rec.batchId);
                    ps.setLong(11, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_t105_dropout_data " +
                "(period_code, school_year, row_order, initial_students, dropout_suspended_students, dropout_rate, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    ps.setInt(4, rec.initialStudents);
                    ps.setInt(5, rec.dropoutSuspendedStudents);
                    setNullableDecimal(ps, 6, rec.dropoutRate);
                    ps.setString(7, sourceMode);
                    ps.setNString(8, rec.notes != null ? rec.notes : "");
                    ps.setNString(9, rec.fileName);
                    setNullableInt(ps, 10, uploadedBy);
                    ps.setString(11, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(SummaryRecord rec, String entrySource, String fileName) {
        if (rec.dropoutRate == null || rec.initialStudents == null || rec.dropoutSuspendedStudents == null) return;
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        String note = String.format(
            "%sNăm học %s có %,d / %,d SV thôi học, bảo lưu → Tỷ lệ T1.05: %.2f%%.",
            prefix, rec.schoolYear, rec.dropoutSuspendedStudents, rec.initialStudents, rec.dropoutRate
        );
        syncToKpiDataPoints(rec.periodCode, rec.schoolYear, rec.dropoutRate, note, entrySource);
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.05' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.05 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for T1.05.", periodCode, schoolYear);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiT105Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, toNVarChar(notes), entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiT105Controller', 1)",
                    kpiId, periodId, actualValue, toNVarChar(notes), entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.05 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.05");
        res.put("active_period", targetPeriod);

        String targetSchoolYear = normalizeSchoolYear(targetPeriod);
        String targetKey = KpiPeriodValidationHelper.canonicalKey(targetPeriod);
        String querySchoolYear = targetSchoolYear != null ? targetSchoolYear : targetPeriod;

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, initial_students, dropout_suspended_students, dropout_rate, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_t105_dropout_data WHERE period_code = ? OR school_year = ? ORDER BY id DESC",
            targetPeriod, querySchoolYear
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;

        for (Map<String, Object> row : dbRows) {
            String pCode = Objects.toString(row.get("period_code"), "");
            String sYear = Objects.toString(row.get("school_year"), "");
            String rowKey = KpiPeriodValidationHelper.canonicalKey(!pCode.isEmpty() ? pCode : sYear);

            // Defensively enforce exact single school-year match even for legacy/mocked rows
            boolean matches = pCode.equalsIgnoreCase(targetPeriod)
                    || (targetSchoolYear != null && sYear.equalsIgnoreCase(targetSchoolYear))
                    || (!targetKey.isEmpty() && targetKey.equals(rowKey));
            if (!matches) {
                continue;
            }

            JSONObject jo = new JSONObject();
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", sYear);
            jo.put("row_order", row.get("row_order"));

            putNullableInt(jo, "initial_students", row.get("initial_students"));
            putNullableInt(jo, "dropout_suspended_students", row.get("dropout_suspended_students"));
            putNullableDouble(jo, "dropout_rate", row.get("dropout_rate"));

            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");

            if (activeRow == null) {
                activeRow = jo;
                rowsArr.put(jo);
            }
        }

        res.put("rows", rowsArr);

        if (activeRow != null) {
            Object rate = activeRow.opt("dropout_rate");
            res.put("active_row", activeRow);
            res.put("active_period_code", activeRow.getString("period_code"));
            res.put("active_school_year", activeRow.getString("school_year"));
            res.put("active_rate", rate != null ? rate : JSONObject.NULL);

            if (rate != null && rate != JSONObject.NULL) {
                String fileSrc = activeRow.optString("file_name", "Excel");
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: Năm học %s có %,d / %,d SV thôi học, bảo lưu → Tỷ lệ T1.05: %.2f%%.",
                    fileSrc, activeRow.getString("school_year"),
                    activeRow.optInt("dropout_suspended_students", 0), activeRow.optInt("initial_students", 0),
                    activeRow.optDouble("dropout_rate", 0.0)
                ));
            }
            String fileName = activeRow.optString("file_name", "");
            String uploadedAt = activeRow.optString("uploaded_at", "");
            String batchId = activeRow.optString("batch_id", "");
            if (!fileName.isEmpty()) res.put("file_name", fileName);
            if (!uploadedAt.isEmpty()) res.put("uploaded_at", uploadedAt);
            if (!batchId.isEmpty()) res.put("batch_id", batchId);
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_period_code", targetPeriod);
            res.put("active_school_year", targetSchoolYear != null ? targetSchoolYear : "");
            res.put("active_rate", JSONObject.NULL);
        }

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededT105(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "T1.05", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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
        Integer dropoutSuspendedStudents;
        Integer initialStudents;
        Double dropoutRate;
        String notes;
        String fileName;
        String batchId;
    }
}
