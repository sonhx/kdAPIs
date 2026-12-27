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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiN308Controller - Dedicated REST endpoints for combined manual/Excel input of KPI N3.03 & N3.08 (P. QLKHCN & HTQT)
 * - N3.03: "Tỷ lệ công bố quốc tế" = Số bài báo Scopus/WoS / Tổng bài báo × 100%
 * - N3.08: "Tỷ lệ bài báo đăng tạp chí uy tín" = (Bài báo Q1 + Bài báo Q2) / Tổng bài báo × 100%
 * Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 * Manual/Excel entries lock the period (is_auto_locked = 1) so automated OpenAlex/Scopus/WoS/SCImago sync will not overwrite them.
 */
@RestController
@RequestMapping({"/api/kpi/n308", "/kpi/n308", "/api/kpi/n303", "/kpi/n303"})
public class KpiN308Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiN308Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_n303_n308_bai_bao_quoc_te_uy_tin.xlsx";
    private static final String TEMPLATE_N303_FILENAME = "mau_n303_cong_bo_quoc_te.xlsx";
    private static final String TEMPLATE_N308_FILENAME = "mau_n308_bai_bao_tap_chi_uy_tin.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_n308_prestigious_papers_summary is managed via migration V72.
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
    // 1. GET /kpi/n308/template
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
            log.error("Error downloading N3.08 template", e);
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
    // 1b. GET /kpi/n303/template/separate or /kpi/n308/template/separate (qa-dashboard admin)
    // -------------------------------------------------------------------------
    @GetMapping("/template/separate")
    public ResponseEntity<byte[]> downloadSeparateTemplate(
            HttpServletRequest request,
            @RequestParam(value = "kpi_code", required = false) String kpiCode) {
        try {
            String uri = request != null && request.getRequestURI() != null ? request.getRequestURI().toLowerCase(Locale.ROOT) : "";
            boolean isN303 = "N3.03".equalsIgnoreCase(kpiCode) || uri.contains("/n303/");
            String targetFilename = isN303 ? TEMPLATE_N303_FILENAME : TEMPLATE_N308_FILENAME;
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
            log.error("Error downloading separate N3.03/N3.08 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] buildFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[] years = {"2022-2023", "2023-2024", "2024-2025", "2025-2026", "2026-2027"};

            XSSFFont titleFont = wb.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 13);
            titleFont.setColor(IndexedColors.DARK_BLUE.getIndex());

            CellStyle titleStyle = wb.createCellStyle();
            titleStyle.setFont(titleFont);
            titleStyle.setAlignment(HorizontalAlignment.CENTER);
            titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFFont subFont = wb.createFont();
            subFont.setItalic(true);
            subFont.setFontHeightInPoints((short) 10);
            subFont.setColor(IndexedColors.GREY_50_PERCENT.getIndex());

            CellStyle subStyle = wb.createCellStyle();
            subStyle.setFont(subFont);
            subStyle.setAlignment(HorizontalAlignment.CENTER);

            XSSFFont headerFont = wb.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.WHITE.getIndex());

            XSSFCellStyle headerStyle = wb.createCellStyle();
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 30, (byte) 64, (byte) 175}, null));
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setWrapText(true);
            setThinBorders(headerStyle);

            CellStyle centerCell = wb.createCellStyle();
            centerCell.setAlignment(HorizontalAlignment.CENTER);
            setThinBorders(centerCell);

            CellStyle numCell = wb.createCellStyle();
            numCell.setAlignment(HorizontalAlignment.RIGHT);
            setThinBorders(numCell);

            XSSFCellStyle formulaCell = wb.createCellStyle();
            formulaCell.setAlignment(HorizontalAlignment.RIGHT);
            formulaCell.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 241, (byte) 245, (byte) 249}, null));
            formulaCell.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            setThinBorders(formulaCell);

            CellStyle textCell = wb.createCellStyle();
            textCell.setAlignment(HorizontalAlignment.LEFT);
            setThinBorders(textCell);

            XSSFSheet sheet = wb.createSheet("N3.03_N3.08 - Cong bo QT");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 5));
            Row r0 = sheet.createRow(0);
            r0.setHeightInPoints(26);
            Cell c0 = r0.createCell(0);
            c0.setCellValue("KÊ KHAI KPI N3.03 & N3.08 - CÔNG BỐ QUỐC TẾ (SCOPUS/WoS) & TẠP CHÍ UY TÍN (Q1–Q2)");
            c0.setCellStyle(titleStyle);

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 5));
            Row r1 = sheet.createRow(1);
            Cell c1 = r1.createCell(0);
            c1.setCellValue("Đơn vị: P. QLKHCN & HTQT | Chu kỳ: Năm học | N3.03 = Scopus/WoS / Tổng × 100% | N3.08 = (Q1 + Q2) / Tổng × 100%");
            c1.setCellStyle(subStyle);

            Row hdr = sheet.createRow(3);
            hdr.setHeightInPoints(32);
            String[] headers = {
                "STT",
                "Năm học",
                "Số bài báo Scopus/WoS",
                "Số bài báo Q1",
                "Số bài báo Q2",
                "Tổng số bài báo"
            };
            int[] widths = {2200, 4800, 6200, 5000, 5000, 5400};
            for (int i = 0; i < headers.length; i++) {
                Cell hc = hdr.createCell(i);
                hc.setCellValue(headers[i]);
                hc.setCellStyle(headerStyle);
                sheet.setColumnWidth(i, widths[i]);
            }

            for (int i = 0; i < years.length; i++) {
                int rIdx = 4 + i;
                Row r = sheet.createRow(rIdx);
                r.setHeightInPoints(22);

                Cell sttCell = r.createCell(0);
                sttCell.setCellValue(i + 1);
                sttCell.setCellStyle(centerCell);

                Cell yrCell = r.createCell(1);
                yrCell.setCellValue(years[i]);
                yrCell.setCellStyle(centerCell);

                Cell scopusWosCell = r.createCell(2);
                scopusWosCell.setCellStyle(numCell);

                Cell q1Cell = r.createCell(3);
                q1Cell.setCellStyle(numCell);

                Cell q2Cell = r.createCell(4);
                q2Cell.setCellStyle(numCell);

                Cell totCell = r.createCell(5);
                totCell.setCellStyle(numCell);
            }

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 28000);
            String[] lines = {
                "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU KPI N3.03 & N3.08 (P. QLKHCN & HTQT - CHU KỲ NĂM HỌC)",
                "1. Nhập Số bài báo Scopus/WoS (cho N3.03), Số bài báo Q1, Số bài báo Q2 (cho N3.08) và Tổng số bài báo (mẫu số chung) theo từng năm học.",
                "2. Tỷ lệ N3.03 (%) và N3.08 (%) được hệ thống tự động tính khi tải lên tệp Excel.",
                "3. Điều kiện hợp lệ: Tổng số bài báo > 0; Số bài báo Scopus/WoS ≥ 0 và ≤ Tổng số bài báo; Q1 ≥ 0, Q2 ≥ 0 và (Q1 + Q2) ≤ Tổng số bài báo.",
                "4. Tải lên file Excel trên hệ thống QA-IMS để lưu và đồng bộ đồng thời KPI N3.03 và N3.08. Dữ liệu nhập thủ công sẽ được ưu tiên và khóa tự động ghi đè từ OpenAlex/Scopus/WoS/SCImago cho năm học tương ứng."
            };
            for (int i = 0; i < lines.length; i++) {
                Row ir = info.createRow(i);
                Cell ic = ir.createCell(0);
                ic.setCellValue(lines[i]);
                if (i == 0) ic.setCellStyle(titleStyle);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    private void setThinBorders(CellStyle style) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/n308/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadExcel(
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
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI N3.08.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                parseSheet(dataSheet, evaluator, parsedMap, validationErrors, kpiCode);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedMap.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI N3.08.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && parsedMap.size() == 1 && (kpiCode == null || kpiCode.isBlank())) {
                SummaryRecord rec = parsedMap.values().iterator().next();
                int primaryNum = rec.q1Q2Papers != null ? rec.q1Q2Papers : (rec.scopusWosPapers != null ? rec.scopusWosPapers : 0);
                double primaryRate = rec.prestigiousRate != null ? rec.prestigiousRate : (rec.internationalRate != null ? rec.internationalRate : 0.0);
                JSONObject mj = new JSONObject()
                    .put("total_papers", rec.totalPapers)
                    .put("scopus_wos_papers", rec.scopusWosPapers != null ? rec.scopusWosPapers : JSONObject.NULL)
                    .put("q1_papers", rec.q1Papers != null ? rec.q1Papers : JSONObject.NULL)
                    .put("q2_papers", rec.q2Papers != null ? rec.q2Papers : JSONObject.NULL);
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "N3.08"; incoming.periodCode = rec.periodCode; incoming.reportPeriodLabel = rec.schoolYear;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) primaryNum; incoming.denominator = (double) rec.totalPapers;
                incoming.sharedDenominator = sharedDenominator; incoming.computedValue = primaryRate; incoming.rowCount = 1;
                incoming.metricsJson = mj.toString();
                incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName; incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes); incoming.notes = rec.notes;
                incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%", () -> ensureLegacySeededN308(rec.periodCode),
                    committed -> recomputeN308FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode));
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
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI N3.03 & N3.08 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing N3.03/N3.08 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("n3.08") || norm.contains("n308") || norm.contains("n3.03") || norm.contains("n303")
                    || norm.contains("cong bo") || norm.contains("bai bao") || norm.contains("uy tin") || norm.contains("tong hop")) {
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
                            Map<String, SummaryRecord> parsedMap, List<String> errors, String expectedKpiCode) {
        int headerRowIdx = -1;
        int colStt = 0, colYear = 1, colScopusWos = -1, colQ1 = -1, colQ2 = -1, colTotal = -1, colNotes = -1;

        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundYearCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String text = normalizeText(getCellString(row.getCell(c), evaluator));
                if (text.isEmpty() || text.length() > 60) continue;
                if (text.contains("nam hoc")) {
                    foundYearCol = c;
                } else if (text.contains("scopus") || text.contains("wos") || text.contains("q1") || text.contains("q2") || text.contains("bai bao")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam hoc")) colYear = c;
                    else if (h.contains("scopus") || h.contains("wos") || h.contains("quoc te")) colScopusWos = c;
                    else if (h.contains("q1") && !h.contains("q2")) colQ1 = c;
                    else if (h.contains("q2") && !h.contains("q1")) colQ2 = c;
                    else if (h.contains("tong") && !h.contains("q1") && !h.contains("q2")) colTotal = c;
                    else if (h.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3;
            colQ1 = 2;
            colQ2 = 3;
            colTotal = 5;
        }

        if ("N3.03".equalsIgnoreCase(expectedKpiCode) && colScopusWos < 0) {
            errors.add("Tệp Excel không chứa cột \"Số bài báo Scopus/WoS\" của KPI N3.03. Vui lòng sử dụng đúng file mẫu N3.03.");
            return;
        }
        if ("N3.08".equalsIgnoreCase(expectedKpiCode) && colQ1 < 0 && colQ2 < 0) {
            errors.add("Tệp Excel không chứa cột \"Số bài báo Q1\" / \"Số bài báo Q2\" của KPI N3.08. Vui lòng sử dụng đúng file mẫu N3.08.");
            return;
        }

        int order = 0;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String yearRaw = getCellString(row.getCell(colYear), evaluator);
            String sy = normalizeSchoolYear(yearRaw);
            if (sy == null) continue;

            Integer scopusWosPapers = colScopusWos >= 0 ? parseNonNegativeInt(row.getCell(colScopusWos), evaluator) : null;
            Integer q1Papers = colQ1 >= 0 ? parseNonNegativeInt(row.getCell(colQ1), evaluator) : null;
            Integer q2Papers = colQ2 >= 0 ? parseNonNegativeInt(row.getCell(colQ2), evaluator) : null;
            Integer totalPapers = colTotal >= 0 ? parseNonNegativeInt(row.getCell(colTotal), evaluator) : null;
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if ("N3.03".equalsIgnoreCase(expectedKpiCode)) {
                q1Papers = null;
                q2Papers = null;
            } else if ("N3.08".equalsIgnoreCase(expectedKpiCode)) {
                scopusWosPapers = null;
            }

            if (scopusWosPapers == null && q1Papers == null && q2Papers == null && totalPapers == null) {
                continue;
            }

            String label = "Năm học " + sy;
            if (totalPapers == null || totalPapers <= 0) {
                errors.add(label + ": Tổng số bài báo phải lớn hơn 0.");
                continue;
            }
            if (scopusWosPapers == null && q1Papers == null && q2Papers == null) {
                if ("N3.03".equalsIgnoreCase(expectedKpiCode)) {
                    errors.add(label + ": Vui lòng nhập Số bài báo Scopus/WoS (N3.03).");
                } else if ("N3.08".equalsIgnoreCase(expectedKpiCode)) {
                    errors.add(label + ": Vui lòng nhập Số bài báo Q1 hoặc Q2 (N3.08).");
                } else {
                    errors.add(label + ": Vui lòng nhập ít nhất Số bài báo Scopus/WoS (N3.03) hoặc Số bài báo Q1–Q2 (N3.08).");
                }
                continue;
            }
            if (scopusWosPapers != null && scopusWosPapers > totalPapers) {
                errors.add(label + ": Số bài báo Scopus/WoS (" + scopusWosPapers + ") không được lớn hơn Tổng số bài báo (" + totalPapers + ").");
                continue;
            }

            int q1Val = q1Papers != null ? q1Papers : 0;
            int q2Val = q2Papers != null ? q2Papers : 0;
            if (q1Val < 0 || q2Val < 0) {
                errors.add(label + ": Số bài báo Q1 và Q2 phải ≥ 0.");
                continue;
            }
            int q1q2Val = q1Val + q2Val;
            if (q1q2Val > totalPapers) {
                errors.add(label + ": Tổng bài báo Q1 + Q2 (" + q1q2Val + ") không được lớn hơn Tổng số bài báo (" + totalPapers + ").");
                continue;
            }

            order++;
            Integer stt = parseNonNegativeInt(row.getCell(colStt), evaluator);
            String periodCode = "SCHOOLYEAR_" + sy;

            SummaryRecord rec = new SummaryRecord();
            rec.rowOrder = (stt != null && stt > 0) ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = sy;
            rec.scopusWosPapers = scopusWosPapers;
            rec.internationalRate = scopusWosPapers != null
                    ? Math.round(((double) scopusWosPapers / totalPapers) * 10000.0) / 100.0
                    : null;
            rec.q1Papers = (q1Papers != null || q2Papers != null) ? q1Val : null;
            rec.q2Papers = (q1Papers != null || q2Papers != null) ? q2Val : null;
            rec.q1Q2Papers = (q1Papers != null || q2Papers != null) ? q1q2Val : null;
            rec.totalPapers = totalPapers;
            rec.prestigiousRate = rec.q1Q2Papers != null
                    ? Math.round(((double) rec.q1Q2Papers / totalPapers) * 10000.0) / 100.0
                    : null;
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/n308/save (or /kpi/n303/save) (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping("/save")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String periodCode = normalizePeriod(payload.optString("period", ""), null);
            String sy = normalizeSchoolYear(periodCode);
            String schoolYear = sy != null ? sy : "2025-2026";

            Integer totalPapers = payload.has("total_papers") && !payload.isNull("total_papers") && !payload.optString("total_papers").isBlank()
                    ? payload.optInt("total_papers", -1) : null;
            Integer scopusWosPapers = payload.has("scopus_wos_papers") && !payload.isNull("scopus_wos_papers") && !payload.optString("scopus_wos_papers").isBlank()
                    ? payload.optInt("scopus_wos_papers", -1) : null;
            Integer q1Papers = payload.has("q1_papers") && !payload.isNull("q1_papers") && !payload.optString("q1_papers").isBlank()
                    ? payload.optInt("q1_papers", -1) : null;
            Integer q2Papers = payload.has("q2_papers") && !payload.isNull("q2_papers") && !payload.optString("q2_papers").isBlank()
                    ? payload.optInt("q2_papers", -1) : null;

            if (totalPapers == null || totalPapers <= 0) {
                res.put("status", "ERROR");
                res.put("message", "Tổng số bài báo phải lớn hơn 0.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (scopusWosPapers == null && q1Papers == null && q2Papers == null) {
                res.put("status", "ERROR");
                res.put("message", "Vui lòng nhập ít nhất Số bài báo Scopus/WoS (N3.03) hoặc Số bài báo Q1–Q2 (N3.08).");
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (scopusWosPapers != null && (scopusWosPapers < 0 || scopusWosPapers > totalPapers)) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu N3.03 không hợp lệ: Số bài báo Scopus/WoS phải ≥ 0 và ≤ Tổng số bài báo.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            Integer q1Val = null, q2Val = null, q1q2Papers = null;
            if (q1Papers != null || q2Papers != null) {
                q1Val = q1Papers != null ? q1Papers : 0;
                q2Val = q2Papers != null ? q2Papers : 0;
                if (q1Val < 0 || q2Val < 0 || (q1Val + q2Val) > totalPapers) {
                    res.put("status", "ERROR");
                    res.put("message", "Số liệu N3.08 không hợp lệ: Q1 ≥ 0, Q2 ≥ 0 và (Q1 + Q2) ≤ Tổng số bài báo.");
                    return ResponseEntity.badRequest().body(res.toString());
                }
                q1q2Papers = q1Val + q2Val;
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            SummaryRecord rec = new SummaryRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.scopusWosPapers = scopusWosPapers;
            rec.internationalRate = scopusWosPapers != null
                    ? Math.round(((double) scopusWosPapers / totalPapers) * 10000.0) / 100.0
                    : null;
            rec.q1Papers = q1Val;
            rec.q2Papers = q2Val;
            rec.q1Q2Papers = q1q2Papers;
            rec.totalPapers = totalPapers;
            rec.prestigiousRate = q1q2Papers != null
                    ? Math.round(((double) q1q2Papers / totalPapers) * 10000.0) / 100.0
                    : null;
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI N3.03 & N3.08 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual N3.03/N3.08 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu N3.03/N3.08: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/n308/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching N3.08 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu N3.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/n308/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(@RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            String sy = normalizeSchoolYear(normalizedPeriod);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches("N3.08", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededN308(normalizedPeriod),
                    () -> {
                        jdbcTemplate.update("DELETE FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ?", normalizedPeriod);
                        invalidateKpiCache();
                    },
                    () -> buildDataResponse(normalizedPeriod));
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ?", normalizedPeriod);

            // Release manual lock on kpi_data_points for both N3.03 and N3.08 if locked by KpiN308Controller so auto-sync can resume
            if (deleted > 0) {
                try {
                    Integer periodId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = 7 AND (period_code = ? OR period_code = ?)",
                        Integer.class, normalizedPeriod, sy != null ? sy : normalizedPeriod
                    );
                    if (periodId != null) {
                        for (String code : new String[]{"N3.03", "N3.08"}) {
                            try {
                                Integer kpiId = jdbcTemplate.queryForObject(
                                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                                    Integer.class, code
                                );
                                if (kpiId != null) {
                                    jdbcTemplate.update(
                                        "UPDATE dbo.kpi_data_points SET is_auto_locked = 0, updated_at = GETDATE() " +
                                        "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL AND updated_by_system = 'KpiN308Controller'",
                                        kpiId, periodId
                                    );
                                }
                            } catch (Exception ignore) {}
                        }
                    }
                } catch (Exception ignore) {}
                invalidateKpiCache();
            }

            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting N3.03/N3.08 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu N3.03/N3.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchN308(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("N3.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededN308(p),
            outcome -> recomputeN308FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchN308(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("N3.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchN308(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("N3.08", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeN308FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    private void ensureLegacySeededN308(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, scopus_wos_papers, q1_papers, q2_papers, q1_q2_papers, total_papers, prestigious_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int q1q2 = r.get("q1_q2_papers") instanceof Number ? ((Number) r.get("q1_q2_papers")).intValue() : 0;
            int tot = r.get("total_papers") instanceof Number ? ((Number) r.get("total_papers")).intValue() : 0;
            double rate = r.get("prestigious_rate") instanceof Number ? ((Number) r.get("prestigious_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("N3.08", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_N308_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) q1q2, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
            JSONObject mj = new JSONObject()
                .put("total_papers", tot)
                .put("scopus_wos_papers", r.get("scopus_wos_papers") != null ? ((Number) r.get("scopus_wos_papers")).intValue() : JSONObject.NULL)
                .put("q1_papers", r.get("q1_papers") != null ? ((Number) r.get("q1_papers")).intValue() : JSONObject.NULL)
                .put("q2_papers", r.get("q2_papers") != null ? ((Number) r.get("q2_papers")).intValue() : JSONObject.NULL);
            jdbcTemplate.update("UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'N3.08' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                mj.toString(), periodCode);
        } catch (Exception e) { log.debug("ensureLegacySeededN308 notice: {}", e.getMessage()); }
    }

    private void recomputeN308FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.denominator == null || agg.denominator <= 0) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        int totalPapers = (int) Math.round(agg.denominator);
        int sumScopus = 0, sumQ1 = 0, sumQ2 = 0;
        boolean hasScopus = false, hasQ12 = false;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try {
                    JSONObject mj = new JSONObject(b.metricsJson);
                    if (mj.has("scopus_wos_papers") && !mj.isNull("scopus_wos_papers")) { sumScopus += mj.optInt("scopus_wos_papers", 0); hasScopus = true; }
                    if ((mj.has("q1_papers") && !mj.isNull("q1_papers")) || (mj.has("q2_papers") && !mj.isNull("q2_papers"))) {
                        sumQ1 += mj.optInt("q1_papers", 0); sumQ2 += mj.optInt("q2_papers", 0); hasQ12 = true;
                    }
                } catch (Exception ignore) {}
            }
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        SummaryRecord rec = new SummaryRecord();
        rec.periodCode = periodCode; rec.schoolYear = sy != null ? sy : "2025-2026"; rec.rowOrder = 1;
        rec.totalPapers = totalPapers;
        if (hasScopus) {
            rec.scopusWosPapers = sumScopus;
            rec.internationalRate = Math.round(((double) sumScopus / totalPapers) * 10000.0) / 100.0;
        }
        if (hasQ12) {
            rec.q1Papers = sumQ1; rec.q2Papers = sumQ2; rec.q1Q2Papers = sumQ1 + sumQ2;
            rec.prestigiousRate = Math.round(((double) rec.q1Q2Papers / totalPapers) * 10000.0) / 100.0;
        } else if (agg.numerator != null) {
            rec.q1Q2Papers = (int) Math.round(agg.numerator);
            rec.prestigiousRate = agg.computedValue;
        }
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt (%d tổng bài báo).", activeBatches.size(), totalPapers)
            : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update("DELETE FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ?", periodCode);
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_n308_prestigious_papers_summary SET " +
                "school_year = ?, row_order = ?, " +
                "scopus_wos_papers = COALESCE(?, scopus_wos_papers), " +
                "international_rate = COALESCE(?, international_rate), " +
                "q1_papers = COALESCE(?, q1_papers), " +
                "q2_papers = COALESCE(?, q2_papers), " +
                "q1_q2_papers = COALESCE(?, q1_q2_papers), " +
                "total_papers = ?, " +
                "prestigious_rate = COALESCE(?, prestigious_rate), " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    setNullableInt(ps, 3, rec.scopusWosPapers);
                    setNullableDecimal(ps, 4, rec.internationalRate);
                    setNullableInt(ps, 5, rec.q1Papers);
                    setNullableInt(ps, 6, rec.q2Papers);
                    setNullableInt(ps, 7, rec.q1Q2Papers);
                    setNullableInt(ps, 8, rec.totalPapers);
                    setNullableDecimal(ps, 9, rec.prestigiousRate);
                    ps.setString(10, sourceMode);
                    ps.setString(11, rec.notes != null ? rec.notes : "");
                    ps.setString(12, rec.fileName);
                    setNullableInt(ps, 13, uploadedBy);
                    ps.setString(14, rec.batchId);
                    ps.setLong(15, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_n308_prestigious_papers_summary " +
                "(period_code, school_year, row_order, scopus_wos_papers, international_rate, " +
                "q1_papers, q2_papers, q1_q2_papers, total_papers, prestigious_rate, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.scopusWosPapers);
                    setNullableDecimal(ps, 5, rec.internationalRate);
                    setNullableInt(ps, 6, rec.q1Papers);
                    setNullableInt(ps, 7, rec.q2Papers);
                    setNullableInt(ps, 8, rec.q1Q2Papers);
                    setNullableInt(ps, 9, rec.totalPapers);
                    setNullableDecimal(ps, 10, rec.prestigiousRate);
                    ps.setString(11, sourceMode);
                    ps.setString(12, rec.notes != null ? rec.notes : "");
                    ps.setString(13, rec.fileName);
                    setNullableInt(ps, 14, uploadedBy);
                    ps.setString(15, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(SummaryRecord rec, String entrySource, String fileName) {
        if (rec.totalPapers == null) return;
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";

        if (rec.internationalRate != null && rec.scopusWosPapers != null) {
            String noteN303 = String.format(
                "%sNăm học %s có %,d bài báo Scopus/WoS / %,d tổng bài báo → Tỷ lệ N3.03: %.2f%%.",
                prefix, rec.schoolYear, rec.scopusWosPapers, rec.totalPapers, rec.internationalRate
            );
            syncToKpiDataPoints("N3.03", rec.periodCode, rec.schoolYear, rec.internationalRate, noteN303, entrySource);
        }

        if (rec.prestigiousRate != null && rec.q1Q2Papers != null) {
            String noteN308 = String.format(
                "%sNăm học %s có %,d bài báo Q1–Q2 (Q1: %,d, Q2: %,d) / %,d tổng bài báo → Tỷ lệ N3.08: %.2f%%.",
                prefix, rec.schoolYear, rec.q1Q2Papers,
                rec.q1Papers != null ? rec.q1Papers : 0,
                rec.q2Papers != null ? rec.q2Papers : 0,
                rec.totalPapers, rec.prestigiousRate
            );
            syncToKpiDataPoints("N3.08", rec.periodCode, rec.schoolYear, rec.prestigiousRate, noteN308, entrySource);
        }
    }

    private void syncToKpiDataPoints(String kpiCode, String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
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
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = 7 AND (period_code = ? OR period_code = ?)",
                    Integer.class, periodCode, schoolYear
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for {}.", periodCode, schoolYear, kpiCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiN308Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiN308Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI {} ({}) to kpi_data_points: {}", kpiCode, periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "N3.03_N3.08");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, scopus_wos_papers, international_rate, " +
            "q1_papers, q2_papers, q1_q2_papers, total_papers, prestigious_rate, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_n308_prestigious_papers_summary ORDER BY school_year ASC"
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

            putNullableInt(jo, "scopus_wos_papers", row.get("scopus_wos_papers"));
            putNullableDouble(jo, "international_rate", row.get("international_rate"));
            putNullableInt(jo, "q1_papers", row.get("q1_papers"));
            putNullableInt(jo, "q2_papers", row.get("q2_papers"));
            putNullableInt(jo, "q1_q2_papers", row.get("q1_q2_papers"));
            putNullableInt(jo, "total_papers", row.get("total_papers"));
            putNullableDouble(jo, "prestigious_rate", row.get("prestigious_rate"));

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
            Object rateN303 = selected.opt("international_rate");
            Object rateN308 = selected.opt("prestigious_rate");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_rate", rateN308 != null ? rateN308 : JSONObject.NULL);
            res.put("active_n303_rate", rateN303 != null ? rateN303 : JSONObject.NULL);
            res.put("active_n308_rate", rateN308 != null ? rateN308 : JSONObject.NULL);

            String fileSrc = selected.optString("file_name", "Excel");
            if (rateN303 != null && rateN303 != JSONObject.NULL) {
                res.put("calc_note_n303", String.format(
                    "[Từ \"%s\"]: Năm học %s có %,d bài báo Scopus/WoS / %,d tổng bài báo → Tỷ lệ N3.03: %.2f%%.",
                    fileSrc, selected.getString("school_year"),
                    selected.optInt("scopus_wos_papers", 0),
                    selected.optInt("total_papers", 0),
                    selected.optDouble("international_rate", 0.0)
                ));
            }
            if (rateN308 != null && rateN308 != JSONObject.NULL) {
                String noteN308 = String.format(
                    "[Từ \"%s\"]: Năm học %s có %,d bài báo Q1–Q2 (Q1: %,d, Q2: %,d) / %,d tổng bài báo → Tỷ lệ N3.08: %.2f%%.",
                    fileSrc, selected.getString("school_year"),
                    selected.optInt("q1_q2_papers", 0),
                    selected.optInt("q1_papers", 0),
                    selected.optInt("q2_papers", 0),
                    selected.optInt("total_papers", 0),
                    selected.optDouble("prestigious_rate", 0.0)
                );
                res.put("calc_note", noteN308);
                res.put("calc_note_n308", noteN308);
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
            res.put("active_n303_rate", JSONObject.NULL);
            res.put("active_n308_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededN308(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "N3.08", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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

    // -------------------------------------------------------------------------
    // 6. GET /kpi/n308/analytics (also /kpi/n303/analytics)
    //    Fast single-pass aggregated analytics for N3.03 & N3.08 charts in CategoryDetail
    //    with 5-minute in-memory cache.
    // -------------------------------------------------------------------------
    private static final long ANALYTICS_CACHE_TTL_MS = 5 * 60 * 1000L;
    private final Map<String, CachedAnalytics> analyticsCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static class CachedAnalytics {
        final String payload;
        final long expiresAt;
        CachedAnalytics(String payload, long expiresAt) {
            this.payload = payload;
            this.expiresAt = expiresAt;
        }
    }

    @GetMapping("/analytics")
    public ResponseEntity<String> getAnalytics(
        @RequestParam(value = "kpi", required = false, defaultValue = "N3.08") String kpiCode,
        @RequestParam(value = "refresh", required = false, defaultValue = "false") boolean refresh
    ) {
        String normalizedKpi = "N3.03".equalsIgnoreCase(kpiCode) ? "N3.03" : "N3.08";
        long now = System.currentTimeMillis();
        if (!refresh) {
            CachedAnalytics cached = analyticsCache.get(normalizedKpi);
            if (cached != null && cached.expiresAt > now) {
                return ResponseEntity.ok(cached.payload);
            }
        }

        JSONObject res = new JSONObject();
        try {
            boolean isN303 = "N3.03".equals(normalizedKpi);

            // Single-pass lightweight fetch of all OpenAlex works + best SCImago quartile (~6 ms)
            String worksSql =
                "SELECT w.id, w.publication_year, w.issn_clean, w.journal_source, r.best_quartile " +
                "FROM openalex_works w " +
                "OUTER APPLY ( " +
                "    SELECT TOP 1 best_quartile " +
                "    FROM scimago_rankings " +
                "    WHERE issn_clean = w.issn_clean AND issn_clean IS NOT NULL AND issn_clean <> '' " +
                "    ORDER BY ABS(ranking_year - w.publication_year) ASC, ranking_year DESC " +
                ") r";

            List<Map<String, Object>> works = new ArrayList<>();
            try {
                works = jdbcTemplate.queryForList(worksSql);
            } catch (Exception ex) {
                log.warn("Could not query openalex_works: {}", ex.getMessage());
            }

            int totalWorks = works.size();
            JSONArray quartileDist = new JSONArray();
            JSONArray indexingDist = new JSONArray();
            JSONArray yearlyTrend = new JSONArray();
            JSONArray topJournals = new JSONArray();

            if (totalWorks > 0) {
                // Only query Scopus / WoS tables when N3.03 is requested (never slow down N3.08!)
                Set<Long> scopusWorkIds = new HashSet<>();
                Set<Long> wosWorkIds = new HashSet<>();
                if (isN303) {
                    try {
                        List<Long> scopusIds = jdbcTemplate.queryForList(
                            "SELECT DISTINCT w.id FROM openalex_works w " +
                            "INNER JOIN scopus_journals s ON (w.issn_clean IS NOT NULL AND w.issn_clean <> '' AND (s.issn_clean = w.issn_clean OR s.eissn_clean = w.issn_clean)) " +
                            "UNION " +
                            "SELECT DISTINCT w.id FROM openalex_works w " +
                            "INNER JOIN scopus_journals s ON (w.journal_source IS NOT NULL AND w.journal_source <> '' AND s.title = w.journal_source)",
                            Long.class
                        );
                        scopusWorkIds.addAll(scopusIds);
                    } catch (Exception ex) {
                        log.warn("Could not match Scopus journals for N3.03: {}", ex.getMessage());
                    }
                    try {
                        List<Long> wosIds = jdbcTemplate.queryForList(
                            "SELECT DISTINCT w.id FROM openalex_works w " +
                            "INNER JOIN wos_journals wos ON (w.issn_clean IS NOT NULL AND w.issn_clean <> '' AND (wos.issn_clean = w.issn_clean OR wos.eissn_clean = w.issn_clean)) " +
                            "UNION " +
                            "SELECT DISTINCT w.id FROM openalex_works w " +
                            "INNER JOIN wos_journals wos ON (w.journal_source IS NOT NULL AND w.journal_source <> '' AND wos.journal_title = w.journal_source)",
                            Long.class
                        );
                        wosWorkIds.addAll(wosIds);
                    } catch (Exception ex) {
                        log.warn("Could not match WoS journals for N3.03: {}", ex.getMessage());
                    }
                }

                // Single-pass in-memory aggregation (< 1 ms)
                Map<String, Integer> qMap = new LinkedHashMap<>();
                qMap.put("Q1", 0);
                qMap.put("Q2", 0);
                qMap.put("Q3", 0);
                qMap.put("Q4", 0);
                qMap.put("UNRANKED", 0);

                Map<String, Integer> iMap = new LinkedHashMap<>();
                iMap.put("BOTH", 0);
                iMap.put("SCOPUS_ONLY", 0);
                iMap.put("WOS_ONLY", 0);
                iMap.put("OTHER", 0);

                // year -> [total, q1, q2, q34, sw]
                TreeMap<Integer, int[]> yearMap = new TreeMap<>();
                // journal -> [count, bestQuartileRank]
                Map<String, Integer> journalCount = new HashMap<>();
                Map<String, String> journalQuartile = new HashMap<>();

                for (Map<String, Object> w : works) {
                    long workId = w.get("id") instanceof Number ? ((Number) w.get("id")).longValue() : -1L;
                    Integer pubYear = w.get("publication_year") instanceof Number ? ((Number) w.get("publication_year")).intValue() : null;
                    String journal = w.get("journal_source") != null ? String.valueOf(w.get("journal_source")).trim() : "";
                    String rawQ = w.get("best_quartile") != null ? String.valueOf(w.get("best_quartile")).trim().toUpperCase(Locale.ROOT) : "";
                    String qKey = qMap.containsKey(rawQ) ? rawQ : "UNRANKED";

                    qMap.put(qKey, qMap.get(qKey) + 1);

                    boolean inScopus = isN303 && scopusWorkIds.contains(workId);
                    boolean inWos = isN303 && wosWorkIds.contains(workId);
                    boolean inSw = inScopus || inWos;
                    if (isN303) {
                        if (inScopus && inWos) iMap.put("BOTH", iMap.get("BOTH") + 1);
                        else if (inScopus) iMap.put("SCOPUS_ONLY", iMap.get("SCOPUS_ONLY") + 1);
                        else if (inWos) iMap.put("WOS_ONLY", iMap.get("WOS_ONLY") + 1);
                        else iMap.put("OTHER", iMap.get("OTHER") + 1);
                    }

                    if (pubYear != null && pubYear >= 2015) {
                        int[] arr = yearMap.computeIfAbsent(pubYear, k -> new int[5]);
                        arr[0]++;
                        if ("Q1".equals(qKey)) arr[1]++;
                        else if ("Q2".equals(qKey)) arr[2]++;
                        else if ("Q3".equals(qKey) || "Q4".equals(qKey)) arr[3]++;
                        if (inSw) arr[4]++;
                    }

                    if (!journal.isEmpty()) {
                        boolean includeJournal = isN303 ? inSw : ("Q1".equals(qKey) || "Q2".equals(qKey));
                        if (includeJournal) {
                            journalCount.merge(journal, 1, Integer::sum);
                            if (!rawQ.isEmpty() && (!journalQuartile.containsKey(journal) || "Q1".equals(rawQ))) {
                                journalQuartile.put(journal, rawQ);
                            }
                        }
                    }
                }

                // 1. Quartile distribution
                Map<String, String> qLabels = Map.of(
                    "Q1", "Q1 (Top 25%)",
                    "Q2", "Q2 (25–50%)",
                    "Q3", "Q3 (50–75%)",
                    "Q4", "Q4 (75–100%)",
                    "UNRANKED", "Chưa xếp hạng"
                );
                for (Map.Entry<String, Integer> e : qMap.entrySet()) {
                    JSONObject o = new JSONObject();
                    o.put("code", e.getKey());
                    o.put("label", qLabels.getOrDefault(e.getKey(), e.getKey()));
                    o.put("count", e.getValue());
                    o.put("percentage", Math.round(e.getValue() * 10000.0 / totalWorks) / 100.0);
                    quartileDist.put(o);
                }

                // 2. Indexing distribution (N3.03)
                if (isN303) {
                    Map<String, String> iLabels = Map.of(
                        "BOTH", "Scopus & WoS",
                        "SCOPUS_ONLY", "Chỉ Scopus",
                        "WOS_ONLY", "Chỉ WoS",
                        "OTHER", "Ngoài Scopus/WoS"
                    );
                    for (Map.Entry<String, Integer> e : iMap.entrySet()) {
                        JSONObject o = new JSONObject();
                        o.put("code", e.getKey());
                        o.put("label", iLabels.getOrDefault(e.getKey(), e.getKey()));
                        o.put("count", e.getValue());
                        o.put("percentage", Math.round(e.getValue() * 10000.0 / totalWorks) / 100.0);
                        indexingDist.put(o);
                    }
                }

                // 3. Yearly trend (latest 8 years)
                List<Integer> years = new ArrayList<>(yearMap.keySet());
                int startIdx = Math.max(0, years.size() - 8);
                for (int idx = startIdx; idx < years.size(); idx++) {
                    int yr = years.get(idx);
                    int[] arr = yearMap.get(yr);
                    int tot = arr[0], q1 = arr[1], q2 = arr[2], q34 = arr[3], sw = arr[4];
                    JSONObject o = new JSONObject();
                    o.put("year", String.valueOf(yr));
                    o.put("total", tot);
                    o.put("q1", q1);
                    o.put("q2", q2);
                    o.put("q1_q2", q1 + q2);
                    o.put("q3_q4", q34);
                    o.put("unranked", Math.max(0, tot - q1 - q2 - q34));
                    o.put("q1_q2_rate", tot > 0 ? Math.round((q1 + q2) * 10000.0 / tot) / 100.0 : 0.0);
                    o.put("scopus_wos", sw);
                    o.put("other_index", Math.max(0, tot - sw));
                    o.put("scopus_wos_rate", tot > 0 ? Math.round(sw * 10000.0 / tot) / 100.0 : 0.0);
                    yearlyTrend.put(o);
                }

                // 4. Top 7 journals
                journalCount.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(7)
                    .forEach(e -> {
                        String jName = e.getKey();
                        String shortName = jName.length() > 30 ? jName.substring(0, 28) + "…" : jName;
                        JSONObject o = new JSONObject();
                        o.put("journal", jName);
                        o.put("short_label", shortName);
                        o.put("quartile", journalQuartile.getOrDefault(jName, ""));
                        o.put("count", e.getValue());
                        topJournals.put(o);
                    });
            }

            // Manual summary rows (lightweight)
            JSONArray manualRowsArr = new JSONArray();
            try {
                List<Map<String, Object>> mRows = jdbcTemplate.queryForList(
                    "SELECT school_year, scopus_wos_papers, international_rate, q1_papers, q2_papers, q1_q2_papers, total_papers, prestigious_rate " +
                    "FROM dbo.kpi_n308_prestigious_papers_summary ORDER BY school_year ASC"
                );
                for (Map<String, Object> r : mRows) {
                    JSONObject o = new JSONObject();
                    o.put("school_year", r.get("school_year"));
                    o.put("scopus_wos_papers", r.get("scopus_wos_papers"));
                    o.put("international_rate", r.get("international_rate"));
                    o.put("q1_papers", r.get("q1_papers"));
                    o.put("q2_papers", r.get("q2_papers"));
                    o.put("q1_q2_papers", r.get("q1_q2_papers"));
                    o.put("total_papers", r.get("total_papers"));
                    o.put("prestigious_rate", r.get("prestigious_rate"));
                    manualRowsArr.put(o);
                }
            } catch (Exception ignored) {}

            res.put("status", "SUCCESS");
            res.put("kpi_code", normalizedKpi);
            res.put("has_data", totalWorks > 0 || manualRowsArr.length() > 0);
            res.put("total_works", totalWorks);
            res.put("quartile_distribution", quartileDist);
            res.put("indexing_distribution", indexingDist);
            res.put("yearly_trend", yearlyTrend);
            res.put("top_journals", topJournals);
            res.put("manual_summary", manualRowsArr);

            String payloadStr = res.toString();
            analyticsCache.put(normalizedKpi, new CachedAnalytics(payloadStr, now + ANALYTICS_CACHE_TTL_MS));
            return ResponseEntity.ok(payloadStr);
        } catch (Exception e) {
            log.error("Error computing N3.03/N3.08 analytics", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi tải biểu đồ phân tích N3.03/N3.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    private static class SummaryRecord {
        int rowOrder;
        String periodCode;
        String schoolYear;
        Integer scopusWosPapers;
        Double internationalRate;
        Integer q1Papers;
        Integer q2Papers;
        Integer q1Q2Papers;
        Integer totalPapers;
        Double prestigiousRate;
        String notes;
        String fileName;
        String batchId;
    }
}
