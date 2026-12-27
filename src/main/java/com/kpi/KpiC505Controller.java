package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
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
import java.sql.Types;
import java.text.Normalizer;
import java.time.Year;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiC505Controller - REST endpoints for KPI C5.05
 * "Mức độ hài lòng về phản hồi cải tiến" = Trung bình điểm khảo sát 1–5 (Đơn vị: Điểm).
 * Minimal Excel input form: Term/Period of report + Average satisfaction score (1.00–5.00).
 */
@RestController
@RequestMapping({"/api/kpi/c505", "/kpi/c505"})
public class KpiC505Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiC505Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_c505_hai_long_phan_hoi_cai_tien.xlsx";
    private static final BigDecimal MIN_SCORE = BigDecimal.ONE;
    private static final BigDecimal MAX_SCORE = new BigDecimal("5.00");
    private static final Pattern STRICT_SCHOOL_YEAR_PATTERN = Pattern.compile("^(\\d{4})-(\\d{4})$");

    private static boolean isValidSchoolYearFormat(String raw) {
        if (raw == null) return false;
        Matcher m = STRICT_SCHOOL_YEAR_PATTERN.matcher(raw.trim());
        if (!m.matches()) return false;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        return y1 >= 2000 && y1 <= 2099 && y2 == y1 + 1;
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_c505_feedback_summary is managed via migration V95.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private static class FeedbackSummaryRow {
        String periodCode;
        String reportPeriodLabel;
        int rowOrder;
        BigDecimal averageScore;
        String notes;
        String fileName;
        String batchId;
    }

    private PeriodInfo normalizePeriod(String raw, String fallbackPeriod) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallbackPeriod;
        if (candidate == null || candidate.trim().isEmpty()) {
            int y = Year.now().getValue();
            String sy = (y - 1) + "-" + y;
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }

        String clean = candidate.trim();
        Matcher syMatcher = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        boolean hasSy = syMatcher.find();
        String sy = hasSy ? (syMatcher.group(1) + "-" + syMatcher.group(2)) : null;

        Matcher termMatcher = Pattern.compile(
            "(?:HK|SEMESTER|HOC\\s*KY|HỌC\\s*KỲ)[_\\s-]*([123])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(clean);
        boolean hasTerm = termMatcher.find();
        String hk = hasTerm ? ("HK" + termMatcher.group(1)) : null;

        if (hasSy && hasTerm) {
            return new PeriodInfo("TERM_" + sy + "_" + hk, hk + " " + sy);
        }
        if (hasSy) {
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }

        Matcher yrMatcher = Pattern.compile("(20\\d{2}|19\\d{2})").matcher(clean);
        if (yrMatcher.find()) {
            String yr = yrMatcher.group(1);
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        return new PeriodInfo(clean.toUpperCase(Locale.ROOT), clean);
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

    // -------------------------------------------------------------------------
    // 1. GET /kpi/c505/template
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
            byte[] fallback = buildFallbackWorkbook();
            return buildXlsxDownloadResponse(fallback);
        } catch (Exception e) {
            log.error("Error downloading C5.05 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        ));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("C5.05 - Hai long phan hoi");
            sheet.setColumnWidth(0, 5200);
            sheet.setColumnWidth(1, 4200);
            sheet.setColumnWidth(2, 9000);

            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            sheet.createRow(1).createCell(0)
                 .setCellValue("Biểu mẫu nhập liệu KPI C5.05 — MỨC ĐỘ HÀI LÒNG VỀ PHẢN HỒI CẢI TIẾN");

            Row header = sheet.createRow(3);
            header.createCell(0).setCellValue("Năm học");
            header.createCell(1).setCellValue("Học kỳ");
            header.createCell(2).setCellValue("Điểm trung bình (1–5)");

            Row sample = sheet.createRow(4);
            Cell syCell = sample.createCell(0);
            syCell.setCellValue("2026-2027");
            CellStyle textStyle = wb.createCellStyle();
            textStyle.setDataFormat(wb.createDataFormat().getFormat("@"));
            syCell.setCellStyle(textStyle);
            sample.createCell(1).setCellValue("HK1");

            DataValidationHelper dvHelper = sheet.getDataValidationHelper();
            DataValidationConstraint syConstraint = dvHelper.createCustomConstraint(
                "IFERROR(AND(LEN(A5)=9,MID(A5,5,1)=\"-\",VALUE(LEFT(A5,4))>=2000,VALUE(LEFT(A5,4))<=2099,VALUE(RIGHT(A5,4))=VALUE(LEFT(A5,4))+1),FALSE)"
            );
            CellRangeAddressList syRange = new CellRangeAddressList(4, 4, 0, 0);
            DataValidation syValidation = dvHelper.createValidation(syConstraint, syRange);
            syValidation.setEmptyCellAllowed(false);
            syValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            syValidation.setShowErrorBox(true);
            syValidation.createErrorBox("Định dạng Năm học không hợp lệ", "Vui lòng nhập Năm học theo đúng định dạng yyyy-yyyy (ví dụ: 2025-2026).");
            syValidation.setShowPromptBox(true);
            syValidation.createPromptBox("Định dạng Năm học", "Nhập đúng định dạng yyyy-yyyy (ví dụ: 2025-2026).");
            sheet.addValidationData(syValidation);

            DataValidationConstraint semConstraint = dvHelper.createExplicitListConstraint(new String[]{"HK1", "HK2", "HK3"});
            CellRangeAddressList semRange = new CellRangeAddressList(4, 4, 1, 1);
            DataValidation semValidation = dvHelper.createValidation(semConstraint, semRange);
            semValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            semValidation.setShowErrorBox(true);
            semValidation.createErrorBox("Học kỳ không hợp lệ", "Vui lòng chọn đúng Học kỳ trong danh sách: HK1, HK2 hoặc HK3.");
            sheet.addValidationData(semValidation);

            XSSFSheet guide = wb.createSheet("Huongdan");
            guide.setColumnWidth(0, 24000);
            guide.createRow(0).createCell(0)
                 .setCellValue("HƯỚNG DẪN NHẬP LIỆU KPI C5.05 — MỨC ĐỘ HÀI LÒNG VỀ PHẢN HỒI CẢI TIẾN");
            guide.createRow(1).createCell(0)
                 .setCellValue("1. Giữ nguyên Năm học và Học kỳ khớp với kỳ đang chọn trên thẻ KPI.");
            guide.createRow(2).createCell(0)
                 .setCellValue("2. Nhập Điểm trung bình khảo sát theo thang 1.00 – 5.00 (ví dụ: 4.20).");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/c505/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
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
            @RequestParam(value = "sample_size", required = false) Integer sampleSize,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalFilename = file.getOriginalFilename() != null
                    ? file.getOriginalFilename()
                    : TEMPLATE_FILENAME;
            String lowerName = originalFilename.toLowerCase(Locale.ROOT);
            if (!lowerName.endsWith(".xlsx") && !lowerName.endsWith(".xls")) {
                result.put("status", "ERROR");
                result.put("message", "Chỉ hỗ trợ định dạng tệp Excel (.xlsx hoặc .xls).");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();
            PeriodInfo defaultPeriod = normalizePeriod(period, null);
            Map<String, FeedbackSummaryRow> parsedByPeriod = new LinkedHashMap<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ trong tệp Excel.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                int headerRowIdx = -1;
                int colPeriod = -1;
                int colTerm = -1;
                int colSchoolYear = -1;
                int colScore = -1;
                int colNote = -1;

                int maxScan = Math.min(dataSheet.getLastRowNum(), 12);
                for (int r = 0; r <= maxScan; r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;

                    int pCol = -1, tCol = -1, yCol = -1, sCol = -1, nCol = -1;
                    for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                        String h = normalizeText(getCellString(row.getCell(c), evaluator));
                        if (h.isEmpty()) continue;

                        if (pCol < 0 && (h.contains("ky bao cao") || h.contains("nam / ky")
                                || h.contains("nam/ky") || h.equals("period") || h.contains("term of report"))) {
                            pCol = c;
                        } else if (tCol < 0 && (h.contains("hoc ky") || h.equals("term") || h.equals("ky"))) {
                            tCol = c;
                        } else if (yCol < 0 && (h.contains("nam hoc") || h.equals("nam") || h.equals("nam (*)"))) {
                            yCol = c;
                        } else if (sCol < 0 && (h.contains("diem trung binh") || h.contains("diem")
                                || h.contains("average") || h.contains("score")
                                || h.contains("c5.05") || h.contains("c505") || h.contains("hai long"))) {
                            sCol = c;
                        } else if (nCol < 0 && (h.contains("ghi chu") || h.contains("note"))) {
                            nCol = c;
                        }
                    }

                    boolean hasPeriodCol = (pCol >= 0) || (tCol >= 0) || (yCol >= 0);
                    if (hasPeriodCol && sCol >= 0) {
                        headerRowIdx = r;
                        colPeriod = pCol;
                        colTerm = tCol;
                        colSchoolYear = yCol;
                        colScore = sCol;
                        colNote = nCol;
                        break;
                    }
                }

                if (headerRowIdx < 0 || colScore < 0) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy cột \"Năm học\", \"Học kỳ\" và \"Điểm trung bình (1–5)\" trong tệp Excel. Vui lòng dùng đúng tệp mẫu C5.05.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                int rowOrder = 0;
                for (int r = headerRowIdx + 1; r <= dataSheet.getLastRowNum(); r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;

                    String firstCol = normalizeText(getCellString(row.getCell(0), evaluator));
                    if (firstCol.startsWith("ghi chu") || firstCol.startsWith("luu y")
                            || firstCol.startsWith("huong dan") || firstCol.startsWith("tong")) {
                        break;
                    }

                    String rawPeriod;
                    String rawSchoolYearForValidation = null;
                    if (colPeriod >= 0) {
                        rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
                    } else if (colTerm >= 0 && colSchoolYear >= 0) {
                        String tVal = getCellString(row.getCell(colTerm), evaluator);
                        String yVal = getCellString(row.getCell(colSchoolYear), evaluator);
                        rawSchoolYearForValidation = yVal;
                        rawPeriod = (tVal + " " + yVal).trim();
                    } else if (colSchoolYear >= 0) {
                        String yVal = getCellString(row.getCell(colSchoolYear), evaluator);
                        rawSchoolYearForValidation = yVal;
                        rawPeriod = yVal;
                    } else {
                        rawPeriod = getCellString(row.getCell(colTerm), evaluator);
                    }

                    Cell scoreCell = row.getCell(colScore);
                    String rawScoreText = getCellString(scoreCell, evaluator);

                    // Skip completely blank trailing rows
                    if (rawPeriod.isEmpty() && rawScoreText.isEmpty()) {
                        continue;
                    }
                    // Skip pre-filled period row if score cell is blank
                    if (rawScoreText.isEmpty()) {
                        continue;
                    }
                    if (rawPeriod.isEmpty()) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Thiếu thông tin Kỳ báo cáo.");
                        return ResponseEntity.badRequest().body(result.toString());
                    }
                    if (rawSchoolYearForValidation != null && !isValidSchoolYearFormat(rawSchoolYearForValidation)) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Năm học \"" + rawSchoolYearForValidation + "\" không hợp lệ. Vui lòng nhập đúng định dạng yyyy-yyyy (ví dụ: 2025-2026).");
                        return ResponseEntity.badRequest().body(result.toString());
                    }

                    BigDecimal score = parseDecimal(scoreCell, evaluator);
                    if (score == null) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Điểm trung bình \"" + rawScoreText + "\" không phải là số hợp lệ.");
                        return ResponseEntity.badRequest().body(result.toString());
                    }

                    score = score.setScale(2, RoundingMode.HALF_UP);
                    if (score.compareTo(MIN_SCORE) < 0 || score.compareTo(MAX_SCORE) > 0) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Điểm trung bình (" + score + ") phải nằm trong khoảng từ 1.00 đến 5.00.");
                        return ResponseEntity.badRequest().body(result.toString());
                    }

                    PeriodInfo pi = normalizePeriod(rawPeriod, defaultPeriod.periodCode);
                    String notes = colNote >= 0 ? getCellString(row.getCell(colNote), evaluator) : "";

                    rowOrder++;
                    FeedbackSummaryRow rec = new FeedbackSummaryRow();
                    rec.periodCode = pi.periodCode;
                    rec.reportPeriodLabel = pi.label;
                    rec.rowOrder = rowOrder;
                    rec.averageScore = score;
                    rec.notes = notes;
                    rec.fileName = originalFilename;
                    rec.batchId = batchId;

                    parsedByPeriod.put(pi.periodCode, rec);
                }
            }

            if (parsedByPeriod.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel chưa có giá trị Điểm trung bình (1–5). Vui lòng nhập điểm vào ô màu vàng rồi tải lên lại.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Enforce Policy 1A: strict single-cycle validation against selected KPI card period
            String cycleError = KpiPeriodValidationHelper.validateSingleCycle(period, parsedByPeriod.keySet());
            if (cycleError != null) {
                result.put("status", "ERROR");
                result.put("message", cycleError);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && parsedByPeriod.size() == 1) {
                FeedbackSummaryRow rec = parsedByPeriod.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "C5.05";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.reportPeriodLabel;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.SCORE;
                incoming.scoreValue = rec.averageScore.doubleValue();
                incoming.sampleSize = (sampleSize != null && sampleSize > 0) ? sampleSize : null;
                incoming.computedValue = rec.averageScore.doubleValue();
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
                    dryRun, confirmWarnings, "Điểm", () -> ensureLegacySeededC505(rec.periodCode),
                    committed -> recomputeC505FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode, true));
            }

            // Persist parsed record(s)
            String activePeriod = defaultPeriod.periodCode;
            for (FeedbackSummaryRow rec : parsedByPeriod.values()) {
                deleteExistingPeriodRows(rec.periodCode);

                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_c505_feedback_summary " +
                    "(period_code, report_period_label, row_order, average_score, source_mode, validation_status, " +
                    "notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                    "VALUES (?, ?, ?, ?, N'EXCEL_UPLOAD', N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                    ps -> {
                        ps.setString(1, rec.periodCode);
                        ps.setString(2, rec.reportPeriodLabel);
                        ps.setInt(3, rec.rowOrder);
                        ps.setBigDecimal(4, rec.averageScore);
                        if (rec.notes == null || rec.notes.trim().isEmpty()) {
                            ps.setNull(5, Types.NVARCHAR);
                        } else {
                            ps.setString(5, rec.notes.trim());
                        }
                        ps.setString(6, rec.fileName);
                        if (uploadedBy != null) {
                            ps.setInt(7, uploadedBy);
                        } else {
                            ps.setNull(7, Types.INTEGER);
                        }
                        ps.setString(8, rec.batchId);
                    }
                );

                activePeriod = rec.periodCode;
                String syncNote = String.format(
                    "[Từ tệp \"%s\"]: Kỳ %s — Điểm trung bình hài lòng về phản hồi cải tiến (C5.05) = %.2f / 5.00.",
                    rec.fileName, rec.reportPeriodLabel, rec.averageScore.doubleValue()
                );
                syncToKpiDataPoints(rec.periodCode, rec.reportPeriodLabel, rec.averageScore, syncNote, "EXCEL_UPLOAD");
            }

            JSONObject dataRes = buildDataResponse(activePeriod, true);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", "Đã tải lên và lưu dữ liệu KPI C5.05 thành công.");
            return ResponseEntity.ok(dataRes.toString());
        } catch (Exception e) {
            log.error("Error parsing/uploading C5.05 Excel file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi đọc tệp Excel C5.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/c505/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false, defaultValue = "true") boolean exactPeriod) {
        try {
            String targetPeriod = (period != null && !period.trim().isEmpty())
                    ? normalizePeriod(period, null).periodCode
                    : null;
            JSONObject dataRes = buildDataResponse(targetPeriod, exactPeriod && targetPeriod != null);
            dataRes.put("status", "SUCCESS");
            return ResponseEntity.ok(dataRes.toString());
        } catch (Exception e) {
            log.error("Error retrieving C5.05 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể tải dữ liệu C5.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. DELETE /kpi/c505/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            if (period == null || period.trim().isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Vui lòng cung cấp kỳ báo cáo cần xóa.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            PeriodInfo target = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches("C5.05", target.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.SCORE, actorId, actorName, () -> ensureLegacySeededC505(target.periodCode),
                    () -> deleteExistingPeriodRows(target.periodCode),
                    () -> buildDataResponse(target.periodCode, true));
            }
            int deleted = deleteExistingPeriodRows(target.periodCode);

            JSONObject dataRes = buildDataResponse(target.periodCode, true);
            dataRes.put("status", "SUCCESS");
            dataRes.put("deleted_count", deleted);
            dataRes.put("message", "Đã xóa dữ liệu KPI C5.05 cho kỳ " + target.label + ".");
            return ResponseEntity.ok(dataRes.toString());
        } catch (Exception e) {
            log.error("Error deleting C5.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu C5.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchC505(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo target = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("C5.05", target.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.SCORE,
            batchId, actorId, actorName, () -> ensureLegacySeededC505(target.periodCode),
            outcome -> recomputeC505FromActiveBatches(target.periodCode, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(target.periodCode, true));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchC505(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo target = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("C5.05", target.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(target.periodCode, true));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchC505(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo target = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("C5.05", target.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.SCORE,
            body, outcome -> recomputeC505FromActiveBatches(target.periodCode, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(target.periodCode, true));
    }

    private void ensureLegacySeededC505(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, average_score, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_c505_feedback_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            double score = r.get("average_score") instanceof Number ? ((Number) r.get("average_score")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("C5.05", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_C505_" + periodCode),
                KpiShortFormController.ShortShape.SCORE, score, null, score, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededC505 notice: {}", e.getMessage()); }
    }

    private void recomputeC505FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            deleteExistingPeriodRows(periodCode);
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        PeriodInfo pi = normalizePeriod(periodCode, null);
        BigDecimal avgScore = BigDecimal.valueOf(agg.computedValue).setScale(2, RoundingMode.HALF_UP);
        String fileName = activeBatches.size() == 1 ? latest.fileName : (activeBatches.size() + " đợt khảo sát (TB gia quyền)");
        deleteExistingPeriodRows(periodCode);
        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_c505_feedback_summary " +
            "(period_code, report_period_label, row_order, average_score, source_mode, validation_status, " +
            "notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
            "VALUES (?, ?, 1, ?, N'EXCEL_UPLOAD', N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
            ps -> {
                ps.setString(1, periodCode);
                ps.setString(2, pi.label);
                ps.setBigDecimal(3, avgScore);
                if (latest.notes == null || latest.notes.trim().isEmpty()) ps.setNull(4, Types.NVARCHAR);
                else ps.setString(4, latest.notes.trim());
                if (fileName == null || fileName.trim().isEmpty()) ps.setNull(5, Types.NVARCHAR);
                else ps.setString(5, fileName);
                if (actorId != null) ps.setInt(6, actorId);
                else ps.setNull(6, Types.INTEGER);
                ps.setString(7, latest.batchId);
            }
        );
        String syncNote = String.format(
            "[Từ \"%s\"]: Kỳ %s — Điểm trung bình hài lòng về phản hồi cải tiến (C5.05) = %.2f / 5.00.",
            fileName != null ? fileName : "Excel", pi.label, avgScore.doubleValue()
        );
        syncToKpiDataPoints(periodCode, pi.label, avgScore, syncNote, "EXCEL_UPLOAD");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private int deleteExistingPeriodRows(String periodCode) {
        String targetKey = KpiPeriodValidationHelper.canonicalKey(periodCode);
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT id, period_code FROM dbo.kpi_c505_feedback_summary"
        );
        int deleted = 0;
        for (Map<String, Object> row : existing) {
            String rowCode = Objects.toString(row.get("period_code"), "");
            if (rowCode.equalsIgnoreCase(periodCode)
                    || (!targetKey.isEmpty() && targetKey.equals(KpiPeriodValidationHelper.canonicalKey(rowCode)))) {
                deleted += jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_c505_feedback_summary WHERE id = ?",
                    row.get("id")
                );
            }
        }
        return deleted;
    }

    private Sheet findDataSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (!name.contains("huong") && !name.contains("guide")) {
                return s;
            }
        }
        return workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
    }

    private JSONObject buildDataResponse(String targetPeriod, boolean exactOnly) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "C5.05");
        res.put("active_period", targetPeriod != null ? targetPeriod : JSONObject.NULL);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, average_score, source_mode, " +
            "validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_c505_feedback_summary ORDER BY report_period_label DESC, id DESC"
        );

        String targetKey = targetPeriod != null ? KpiPeriodValidationHelper.canonicalKey(targetPeriod) : "";
        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String label = Objects.toString(row.get("report_period_label"), "");
            double score = row.get("average_score") != null
                    ? ((Number) row.get("average_score")).doubleValue()
                    : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("report_period_label", label);
            jo.put("row_order", row.get("row_order"));
            jo.put("average_score", score);
            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (latestRow == null) {
                latestRow = jo;
            }
            if (activeRow == null && !targetKey.isEmpty()) {
                if (pCode.equalsIgnoreCase(targetPeriod)
                        || targetKey.equals(KpiPeriodValidationHelper.canonicalKey(pCode))
                        || targetKey.equals(KpiPeriodValidationHelper.canonicalKey(label))) {
                    activeRow = jo;
                }
            }
        }

        JSONObject selected = activeRow != null ? activeRow : (exactOnly ? null : latestRow);
        res.put("rows", rowsArr);

        if (selected != null) {
            double avgVal = selected.getDouble("average_score");
            String label = selected.getString("report_period_label");
            String fileName = selected.optString("file_name", TEMPLATE_FILENAME);

            res.put("active_period", selected.getString("period_code"));
            res.put("active_row", selected);
            res.put("active_report_label", label);
            res.put("active_value", avgVal);
            res.put("file_name", fileName);
            res.put("uploaded_at", selected.optString("uploaded_at", ""));
            res.put("batch_id", selected.optString("batch_id", ""));
            res.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Kỳ %s — Điểm trung bình hài lòng về phản hồi cải tiến (C5.05) = %.2f / 5.00.",
                fileName, label, avgVal
            ));
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_report_label", targetPeriod != null ? KpiPeriodValidationHelper.formatDisplayLabel(targetPeriod) : "");
            res.put("active_value", JSONObject.NULL);
        }

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isBlank()) {
            ensureLegacySeededC505(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "C5.05", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        return res;
    }

    private void syncToKpiDataPoints(String periodCode, String reportLabel, BigDecimal actualValue,
                                     String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'C5.05' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition C5.05 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + reportLabel.replace(" ", "%") + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for C5.05.", periodCode);
                return;
            }

            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiC505Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiC505Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI C5.05 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv == null) return "";
                switch (cv.getCellType()) {
                    case STRING:
                        return cv.getStringValue().trim();
                    case NUMERIC:
                        double d = cv.getNumberValue();
                        if (d == Math.floor(d) && !Double.isInfinite(d)) {
                            return String.valueOf((long) d);
                        }
                        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
                    case BOOLEAN:
                        return String.valueOf(cv.getBooleanValue());
                    default:
                        return "";
                }
            }
            if (type == CellType.STRING) {
                return cell.getStringCellValue().trim();
            }
            if (type == CellType.NUMERIC) {
                double d = cell.getNumericCellValue();
                if (d == Math.floor(d) && !Double.isInfinite(d)) {
                    return String.valueOf((long) d);
                }
                return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            }
            if (type == CellType.BOOLEAN) {
                return String.valueOf(cell.getBooleanCellValue());
            }
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    private BigDecimal parseDecimal(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC) {
                return BigDecimal.valueOf(cell.getNumericCellValue());
            }
            if (cell.getCellType() == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv != null && cv.getCellType() == CellType.NUMERIC) {
                    return BigDecimal.valueOf(cv.getNumberValue());
                }
            }
            String s = getCellString(cell, evaluator).replace(",", ".").replaceAll("[^0-9.\\-]", "");
            if (s.isEmpty()) return null;
            return new BigDecimal(s);
        } catch (Exception e) {
            return null;
        }
    }
}
