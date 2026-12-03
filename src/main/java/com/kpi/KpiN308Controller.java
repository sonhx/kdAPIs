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
    private static final String TEMPLATE_FILENAME = "mau_n308_bai_bao_tap_chi_uy_tin.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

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
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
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
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 9));
            Row r0 = sheet.createRow(0);
            r0.setHeightInPoints(26);
            Cell c0 = r0.createCell(0);
            c0.setCellValue("KÊ KHAI KPI N3.03 & N3.08 - CÔNG BỐ QUỐC TẾ (SCOPUS/WoS) & TẠP CHÍ UY TÍN (Q1–Q2)");
            c0.setCellStyle(titleStyle);

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 9));
            Row r1 = sheet.createRow(1);
            Cell c1 = r1.createCell(0);
            c1.setCellValue("Đơn vị: P. QLKHCN & HTQT | Chu kỳ: Năm học | N3.03 = Scopus/WoS / Tổng × 100% | N3.08 = (Q1 + Q2) / Tổng × 100%");
            c1.setCellStyle(subStyle);

            Row hdr = sheet.createRow(3);
            hdr.setHeightInPoints(32);
            String[] headers = {
                "STT",
                "Năm học (*)",
                "Số bài báo Scopus/WoS (*)",
                "Số bài báo Q1 (*)",
                "Số bài báo Q2 (*)",
                "Tổng bài báo Q1–Q2",
                "Tổng số bài báo (*)",
                "Tỷ lệ N3.03 (%)",
                "Tỷ lệ N3.08 (%)",
                "Ghi chú"
            };
            int[] widths = {2200, 4800, 6200, 5000, 5000, 5400, 5400, 4800, 4800, 7800};
            for (int i = 0; i < headers.length; i++) {
                Cell hc = hdr.createCell(i);
                hc.setCellValue(headers[i]);
                hc.setCellStyle(headerStyle);
                sheet.setColumnWidth(i, widths[i]);
            }

            for (int i = 0; i < years.length; i++) {
                int rIdx = 4 + i;
                int excelRow = rIdx + 1;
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

                Cell q12Cell = r.createCell(5);
                q12Cell.setCellFormula("IF(OR(ISNUMBER(D" + excelRow + "),ISNUMBER(E" + excelRow + ")),SUM(D" + excelRow + ":E" + excelRow + "),\"\")");
                q12Cell.setCellStyle(formulaCell);

                Cell totCell = r.createCell(6);
                totCell.setCellStyle(numCell);

                Cell n303RateCell = r.createCell(7);
                n303RateCell.setCellFormula(
                    "IF(AND(ISNUMBER(G" + excelRow + "),G" + excelRow + ">0,ISNUMBER(C" + excelRow + ")),ROUND(C" + excelRow + "/G" + excelRow + "*100,2),\"\")"
                );
                n303RateCell.setCellStyle(formulaCell);

                Cell n308RateCell = r.createCell(8);
                n308RateCell.setCellFormula(
                    "IF(AND(ISNUMBER(G" + excelRow + "),G" + excelRow + ">0,ISNUMBER(F" + excelRow + ")),ROUND(F" + excelRow + "/G" + excelRow + "*100,2),\"\")"
                );
                n308RateCell.setCellStyle(formulaCell);

                Cell noteCell = r.createCell(9);
                noteCell.setCellStyle(textCell);
            }

            XSSFSheet info = wb.createSheet("Huong dan");
            info.setColumnWidth(0, 28000);
            String[] lines = {
                "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU KPI N3.03 & N3.08 (P. QLKHCN & HTQT - CHU KỲ NĂM HỌC)",
                "1. Nhập Số bài báo Scopus/WoS (cho N3.03), Số bài báo Q1, Số bài báo Q2 (cho N3.08) và Tổng số bài báo (mẫu số chung) theo từng năm học.",
                "2. Các cột 'Tổng bài báo Q1–Q2', 'Tỷ lệ N3.03 (%)' và 'Tỷ lệ N3.08 (%)' có công thức tự động, không cần nhập tay.",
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
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
            String batchId = UUID.randomUUID().toString();

            Map<String, SummaryRecord> parsedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = file.getInputStream(); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI N3.08.");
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
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI N3.08.");
                return ResponseEntity.badRequest().body(result.toString());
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
                            Map<String, SummaryRecord> parsedMap, List<String> errors) {
        int headerRowIdx = -1;
        int colStt = 0, colYear = 1, colScopusWos = -1, colQ1 = 2, colQ2 = 3, colTotal = 5, colNotes = 7;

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

        if (headerRowIdx < 0) headerRowIdx = 3;

        int order = 0;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String yearRaw = getCellString(row.getCell(colYear), evaluator);
            String sy = normalizeSchoolYear(yearRaw);
            if (sy == null) continue;

            Integer scopusWosPapers = colScopusWos >= 0 ? parseNonNegativeInt(row.getCell(colScopusWos), evaluator) : null;
            Integer q1Papers = parseNonNegativeInt(row.getCell(colQ1), evaluator);
            Integer q2Papers = parseNonNegativeInt(row.getCell(colQ2), evaluator);
            Integer totalPapers = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            String note = getCellString(row.getCell(colNotes), evaluator);

            if (scopusWosPapers == null && q1Papers == null && q2Papers == null && totalPapers == null) {
                continue;
            }

            String label = "Năm học " + sy;
            if (totalPapers == null || totalPapers <= 0) {
                errors.add(label + ": Tổng số bài báo phải lớn hơn 0.");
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
    public ResponseEntity<String> deleteData(@RequestParam(value = "period", required = false) String period) {
        JSONObject res = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            String sy = normalizeSchoolYear(normalizedPeriod);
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

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_n308_prestigious_papers_summary WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_n308_prestigious_papers_summary SET " +
                "school_year = ?, row_order = ?, scopus_wos_papers = ?, international_rate = ?, " +
                "q1_papers = ?, q2_papers = ?, q1_q2_papers = ?, total_papers = ?, prestigious_rate = ?, " +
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
