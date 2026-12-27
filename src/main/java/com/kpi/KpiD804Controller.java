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
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiD804Controller - Dedicated REST endpoints for manual & Excel input of KPI D8.04
 * "Tỷ lệ dữ liệu cập nhật trên Dashboard QA" = (Số KPI được cập nhật / Tổng số KPI) × 100%
 * Unit: % | Source: Dashboard QA | Owner: TT KT&ĐBCLGD | Cycle: Hàng quý (Quý + Năm)
 *
 * Manual/Excel entries enforce Policy 1A (strict single-quarter cycle matching against the KPI card)
 * and lock the period (is_auto_locked = 1) so automated daily sync does not overwrite manual entries.
 */
@RestController
@RequestMapping({"/api/kpi/d804", "/kpi/d804"})
public class KpiD804Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiD804Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_d804_du_lieu_dashboard_qa.xlsx";

    private static final Pattern QUARTER_TOKEN_PATTERN = Pattern.compile(
            "^(?:QUÝ|QUY|QUARTER|Q)?[\\s_-]*([1-4])$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern QUARTER_YQ_PATTERN = Pattern.compile(
            "(?:QUARTER(?:LY)?[_\\s-]*)?(20\\d{2}|19\\d{2})\\s*[-/_\\s]\\s*(?:QUÝ|QUY|QUARTER|Q)[_\\s-]*([1-4])\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern QUARTER_QY_PATTERN = Pattern.compile(
            "(?:QUARTER(?:LY)?[_\\s-]*|QUÝ\\s*|QUY\\s*|Q\\s*)([1-4])(?:\\s*[-/_]\\s*|\\s+(?:NĂM|NAM)\\s+|\\s+)(20\\d{2}|19\\d{2})\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(19\\d{2}|20\\d{2}|2100)\\b");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiD804CalculationService kpiD804CalculationService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_d804_dashboard_update_summary is managed via migration V97.
    }

    private static class QuarterPeriod {
        final int quarterNum;
        final int reportYear;
        final String periodCode;
        final String shortCode;
        final String label;

        QuarterPeriod(int quarterNum, int reportYear) {
            this.quarterNum = quarterNum;
            this.reportYear = reportYear;
            this.periodCode = "QUARTERLY_" + reportYear + "_Q" + quarterNum;
            this.shortCode = reportYear + "-Q" + quarterNum;
            this.label = "Q" + quarterNum + "/" + reportYear;
        }
    }

    private static class SummaryRow {
        QuarterPeriod period;
        int rowOrder;
        int updatedKpis;
        int totalKpis;
        BigDecimal updateRate;
        String fileName;
        String batchId;
    }

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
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

    private Integer parseQuarterNum(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String clean = raw.trim();
        Matcher m = QUARTER_TOKEN_PATTERN.matcher(clean);
        if (m.matches()) {
            return Integer.parseInt(m.group(1));
        }
        return null;
    }

    private Integer parseYearNum(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        Matcher m = YEAR_PATTERN.matcher(raw.trim());
        if (m.find()) {
            int y = Integer.parseInt(m.group(1));
            if (y >= 1900 && y <= 2100) return y;
        }
        return null;
    }

    private QuarterPeriod parseQuarterPeriodFromString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String clean = raw.trim();

        Matcher mYq = QUARTER_YQ_PATTERN.matcher(clean);
        if (mYq.find()) {
            int y = Integer.parseInt(mYq.group(1));
            int q = Integer.parseInt(mYq.group(2));
            return new QuarterPeriod(q, y);
        }

        Matcher mQy = QUARTER_QY_PATTERN.matcher(clean);
        if (mQy.find()) {
            int q = Integer.parseInt(mQy.group(1));
            int y = Integer.parseInt(mQy.group(2));
            return new QuarterPeriod(q, y);
        }

        return null;
    }

    private QuarterPeriod resolveDefaultQuarter(String periodParam) {
        QuarterPeriod parsed = parseQuarterPeriodFromString(periodParam);
        if (parsed != null) return parsed;

        LocalDate today = LocalDate.now();
        int q = ((today.getMonthValue() - 1) / 3) + 1;
        return new QuarterPeriod(q, today.getYear());
    }

    private BigDecimal computeRate(int updatedKpis, int totalKpis) {
        if (totalKpis <= 0) return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        double pct = (updatedKpis * 100.0) / totalKpis;
        if (pct > 100.0) pct = 100.0;
        if (pct < 0.0) pct = 0.0;
        return BigDecimal.valueOf(pct).setScale(2, RoundingMode.HALF_UP);
    }

    private void invalidateKpiCache() {
        try {
            if (kpiExtendService != null) {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            }
        } catch (Exception ignored) {}
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/d804/template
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
            return buildXlsxDownloadResponse(buildFallbackWorkbook());
        } catch (Exception e) {
            log.error("Error downloading D8.04 template", e);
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
            XSSFSheet sheet = wb.createSheet("D8.04 - Cap nhat Dashboard QA");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 4));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 4));
            sheet.createRow(1).createCell(0)
                 .setCellValue("Biểu mẫu nhập liệu KPI D8.04 — TỶ LỆ DỮ LIỆU CẬP NHẬT TRÊN DASHBOARD QA");

            Row hdr = sheet.createRow(3);
            String[] headers = {
                "Quý", "Năm",
                "Số KPI được cập nhật", "Tổng số KPI"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            QuarterPeriod curr = resolveDefaultQuarter(null);
            Row sample = sheet.createRow(4);
            sample.createCell(0).setCellValue("Q" + curr.quarterNum);
            sample.createCell(1).setCellValue(curr.reportYear);

            XSSFSheet guide = wb.createSheet("Huongdan");
            guide.setColumnWidth(0, 24000);
            guide.createRow(0).createCell(0)
                 .setCellValue("HƯỚNG DẪN NHẬP LIỆU KPI D8.04 — TỶ LỆ DỮ LIỆU CẬP NHẬT TRÊN DASHBOARD QA");
            guide.createRow(1).createCell(0)
                 .setCellValue("1. Giữ nguyên Quý (Q1–Q4) và Năm (YYYY) khớp với kỳ đang chọn trên thẻ KPI D8.04.");
            guide.createRow(2).createCell(0)
                 .setCellValue("2. Nhập Số KPI được cập nhật và Tổng số KPI; hệ thống tự động tính tỷ lệ khi tải lên.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/d804/upload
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
            Map<String, SummaryRow> parsedByPeriod = new LinkedHashMap<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ trong tệp Excel D8.04.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                int headerRowIdx = -1;
                int colQuarter = -1;
                int colYear = -1;
                int colPeriod = -1;
                int colUpdated = -1;
                int colTotal = -1;

                int maxScan = Math.min(dataSheet.getLastRowNum(), 12);
                for (int r = 0; r <= maxScan; r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;

                    int qCol = -1, yCol = -1, pCol = -1, uCol = -1, tCol = -1;
                    for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                        String h = normalizeText(getCellString(row.getCell(c), evaluator));
                        if (h.isEmpty()) continue;

                        if (qCol < 0 && (h.equals("quy") || h.equals("quy (*)") || h.startsWith("quy (") || h.equals("quarter") || h.startsWith("quarter "))) {
                            qCol = c;
                        } else if (yCol < 0 && !h.contains("nam hoc") && (h.equals("nam") || h.equals("nam (*)") || h.startsWith("nam (") || h.equals("year") || h.startsWith("year "))) {
                            yCol = c;
                        } else if (pCol < 0 && (h.contains("ky bao cao") || h.contains("nam / ky") || h.contains("nam/ky") || h.equals("period"))) {
                            pCol = c;
                        } else if (uCol < 0 && (h.contains("duoc cap nhat") || h.contains("da cap nhat") || h.contains("kpi cap nhat") || h.contains("updated"))) {
                            uCol = c;
                        } else if (tCol < 0 && (h.contains("tong so kpi") || h.contains("tong kpi") || h.equals("tong") || h.contains("total"))) {
                            tCol = c;
                        }
                    }

                    boolean hasPeriodCols = (qCol >= 0 && yCol >= 0) || pCol >= 0;
                    if (hasPeriodCols && uCol >= 0 && tCol >= 0) {
                        headerRowIdx = r;
                        colQuarter = qCol;
                        colYear = yCol;
                        colPeriod = pCol;
                        colUpdated = uCol;
                        colTotal = tCol;
                        break;
                    }
                }

                if (headerRowIdx < 0) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy đủ cột chuẩn (\"Quý (*)\", \"Năm (*)\", \"Số KPI được cập nhật (*)\", \"Tổng số KPI (*)\") trong tệp Excel. Vui lòng dùng đúng tệp mẫu D8.04.");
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

                    String rawQuarter = colQuarter >= 0 ? getCellString(row.getCell(colQuarter), evaluator) : "";
                    String rawYear = colYear >= 0 ? getCellString(row.getCell(colYear), evaluator) : "";
                    String rawPeriod = colPeriod >= 0 ? getCellString(row.getCell(colPeriod), evaluator) : "";
                    String rawUpdated = getCellString(row.getCell(colUpdated), evaluator);
                    String rawTotal = getCellString(row.getCell(colTotal), evaluator);

                    // Skip completely blank rows or pre-filled period rows without numeric inputs
                    if (rawUpdated.isEmpty() && rawTotal.isEmpty()) {
                        continue;
                    }

                    QuarterPeriod qp;
                    if (colQuarter >= 0 && colYear >= 0) {
                        Integer qNum = parseQuarterNum(rawQuarter);
                        Integer yNum = parseYearNum(rawYear);
                        if (qNum == null) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Giá trị Quý (\"" + rawQuarter + "\") không hợp lệ. Vui lòng nhập Q1, Q2, Q3 hoặc Q4.");
                            return ResponseEntity.badRequest().body(result.toString());
                        }
                        if (yNum == null) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Giá trị Năm (\"" + rawYear + "\") không hợp lệ. Vui lòng nhập Năm gồm 4 chữ số (vd: 2026).");
                            return ResponseEntity.badRequest().body(result.toString());
                        }
                        qp = new QuarterPeriod(qNum, yNum);
                    } else {
                        qp = parseQuarterPeriodFromString(rawPeriod);
                        if (qp == null) {
                            result.put("status", "ERROR");
                            result.put("message", "Dòng " + (r + 1) + ": Kỳ báo cáo (\"" + rawPeriod + "\") không đúng định dạng Quý/Năm (vd: Q4/2026 hoặc Quý 4/2026).");
                            return ResponseEntity.badRequest().body(result.toString());
                        }
                    }

                    Integer updatedKpis = parseInteger(row.getCell(colUpdated), evaluator);
                    Integer totalKpis = parseInteger(row.getCell(colTotal), evaluator);

                    if (updatedKpis == null || updatedKpis < 0) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Số KPI được cập nhật (\"" + rawUpdated + "\") phải là số nguyên không âm (≥ 0).");
                        return ResponseEntity.badRequest().body(result.toString());
                    }
                    if (totalKpis == null || totalKpis <= 0) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Tổng số KPI (\"" + rawTotal + "\") phải là số nguyên dương (> 0).");
                        return ResponseEntity.badRequest().body(result.toString());
                    }
                    if (updatedKpis > totalKpis) {
                        result.put("status", "ERROR");
                        result.put("message", "Dòng " + (r + 1) + ": Số KPI được cập nhật (" + updatedKpis + ") không được lớn hơn Tổng số KPI (" + totalKpis + ").");
                        return ResponseEntity.badRequest().body(result.toString());
                    }

                    rowOrder++;
                    SummaryRow rec = new SummaryRow();
                    rec.period = qp;
                    rec.rowOrder = rowOrder;
                    rec.updatedKpis = updatedKpis;
                    rec.totalKpis = totalKpis;
                    rec.updateRate = computeRate(updatedKpis, totalKpis);
                    rec.fileName = originalFilename;
                    rec.batchId = batchId;
                    parsedByPeriod.put(qp.periodCode, rec);
                }
            }

            if (parsedByPeriod.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel D8.04. Vui lòng nhập Số KPI được cập nhật và Tổng số KPI.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Policy 1A: Strict single-cycle validation BEFORE writing anything to database
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedByPeriod.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && parsedByPeriod.size() == 1) {
                SummaryRow rec = parsedByPeriod.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "D8.04";
                incoming.periodCode = rec.period.periodCode;
                incoming.reportPeriodLabel = rec.period.label;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
                incoming.numerator = (double) rec.updatedKpis;
                incoming.denominator = (double) rec.totalKpis;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rec.updateRate.doubleValue();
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
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "%", () -> ensureLegacySeededD804(rec.period.periodCode),
                    committed -> recomputeD804FromActiveBatches(rec.period, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.period.periodCode, false));
            }

            String savedPeriodCode = null;
            for (SummaryRow rec : parsedByPeriod.values()) {
                upsertSummaryRow(rec, "EXCEL_UPLOAD", uploadedBy);
                String syncNote = String.format(
                    "[Từ tệp \"%s\"]: Quý %d/%d — %d/%d KPI được cập nhật trên Dashboard QA (%.2f%%).",
                    originalFilename, rec.period.quarterNum, rec.period.reportYear,
                    rec.updatedKpis, rec.totalKpis, rec.updateRate.doubleValue()
                );
                syncToKpiDataPoints(rec.period, rec.updateRate, syncNote, "EXCEL_UPLOAD");
                savedPeriodCode = rec.period.periodCode;
            }

            invalidateKpiCache();

            QuarterPeriod targetQp = parseQuarterPeriodFromString(period);
            String targetPeriod = (targetQp != null && parsedByPeriod.containsKey(targetQp.periodCode))
                    ? targetQp.periodCode
                    : savedPeriodCode;

            JSONObject payload = buildDataResponse(targetPeriod, false);
            payload.put("status", "SUCCESS");
            payload.put("batch_id", batchId);
            payload.put("file_name", originalFilename);
            payload.put("message", String.format(
                "Đã tải lên và lưu dữ liệu KPI D8.04 cho %s thành công.",
                KpiPeriodValidationHelper.formatDisplayLabel(targetPeriod)
            ));
            return ResponseEntity.ok(payload.toString());

        } catch (Exception e) {
            log.error("Error uploading D8.04 Excel", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý tệp Excel KPI D8.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/d804/save (Direct manual entry with Quý + Năm validation)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String cardPeriod = body.get("period") != null ? String.valueOf(body.get("period")).trim() : null;
            String rawQuarter = body.get("quarter") != null ? String.valueOf(body.get("quarter")).trim() : null;
            String rawYear = body.get("year") != null ? String.valueOf(body.get("year")).trim() : null;

            QuarterPeriod qp;
            if ((rawQuarter != null && !rawQuarter.isEmpty()) || (rawYear != null && !rawYear.isEmpty())) {
                Integer qNum = parseQuarterNum(rawQuarter);
                Integer yNum = parseYearNum(rawYear);
                if (qNum == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Vui lòng chọn Quý hợp lệ (Q1, Q2, Q3 hoặc Q4).");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                if (yNum == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Vui lòng nhập Năm hợp lệ gồm 4 chữ số (vd: 2026).");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                qp = new QuarterPeriod(qNum, yNum);
            } else {
                qp = resolveDefaultQuarter(cardPeriod);
            }

            // Validate Quý + Năm against the cycle selected on the KPI card
            if (cardPeriod != null && !cardPeriod.isEmpty()) {
                String mismatchErr = KpiPeriodValidationHelper.validateSingleCycle(cardPeriod, List.of(qp.periodCode));
                if (mismatchErr != null) {
                    result.put("status", "ERROR");
                    result.put("message", mismatchErr.replace("tệp Excel", "biểu mẫu nhập liệu"));
                    return ResponseEntity.badRequest().body(result.toString());
                }
            }

            Integer updatedKpis = parseIntObj(body.get("updated_kpis"));
            Integer totalKpis = parseIntObj(body.get("total_kpis"));
            Integer uploadedBy = parseIntObj(body.get("uploaded_by"));

            if (updatedKpis == null || updatedKpis < 0) {
                result.put("status", "ERROR");
                result.put("message", "Số KPI được cập nhật phải là số nguyên không âm (≥ 0).");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (totalKpis == null || totalKpis <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số KPI phải là số nguyên dương (> 0).");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (updatedKpis > totalKpis) {
                result.put("status", "ERROR");
                result.put("message", "Số KPI được cập nhật (" + updatedKpis + ") không được lớn hơn Tổng số KPI (" + totalKpis + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            SummaryRow rec = new SummaryRow();
            rec.period = qp;
            rec.rowOrder = 1;
            rec.updatedKpis = updatedKpis;
            rec.totalKpis = totalKpis;
            rec.updateRate = computeRate(updatedKpis, totalKpis);
            rec.fileName = null;
            rec.batchId = "D804_MANUAL_" + System.currentTimeMillis();

            upsertSummaryRow(rec, "MANUAL_DIRECT", uploadedBy);
            String syncNote = String.format(
                "[Nhập trực tiếp D8.04]: Quý %d/%d — %d/%d KPI được cập nhật trên Dashboard QA (%.2f%%).",
                qp.quarterNum, qp.reportYear, updatedKpis, totalKpis, rec.updateRate.doubleValue()
            );
            syncToKpiDataPoints(qp, rec.updateRate, syncNote, "MANUAL_DIRECT");
            invalidateKpiCache();

            JSONObject payload = buildDataResponse(qp.periodCode, false);
            payload.put("status", "SUCCESS");
            payload.put("message", String.format(
                "Đã lưu số liệu KPI D8.04 Quý %d/%d: %d/%d KPI (%.2f%%).",
                qp.quarterNum, qp.reportYear, updatedKpis, totalKpis, rec.updateRate.doubleValue()
            ));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error saving manual D8.04 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu số liệu KPI D8.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/d804/sync (Live pull from Dashboard QA via KpiD804CalculationService)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/sync", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> syncFromDashboard(@RequestBody(required = false) Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            if (kpiD804CalculationService == null) {
                result.put("status", "ERROR");
                result.put("message", "Dịch vụ đồng bộ tự động Dashboard QA (KpiD804CalculationService) chưa khả dụng.");
                return ResponseEntity.internalServerError().body(result.toString());
            }

            String rawPeriod = (body != null && body.get("period") != null) ? String.valueOf(body.get("period")).trim() : null;
            Integer uploadedBy = (body != null) ? parseIntObj(body.get("uploaded_by")) : null;
            QuarterPeriod qp = resolveDefaultQuarter(rawPeriod);

            JSONObject syncRes = kpiD804CalculationService.calculateAndSaveD804(null);
            if (!"SUCCESS".equalsIgnoreCase(syncRes.optString("status"))) {
                result.put("status", "ERROR");
                result.put("message", syncRes.optString("message", "Không thể đồng bộ từ Dashboard QA."));
                return ResponseEntity.internalServerError().body(result.toString());
            }

            int updatedKpis = syncRes.optInt("updated_kpis", 0);
            int totalKpis = Math.max(1, syncRes.optInt("total_kpis", 1));
            if (updatedKpis > totalKpis) updatedKpis = totalKpis;

            SummaryRow rec = new SummaryRow();
            rec.period = qp;
            rec.rowOrder = 1;
            rec.updatedKpis = updatedKpis;
            rec.totalKpis = totalKpis;
            rec.updateRate = computeRate(updatedKpis, totalKpis);
            rec.fileName = null;
            rec.batchId = "D804_SYNC_" + System.currentTimeMillis();

            upsertSummaryRow(rec, "DASHBOARD_SYNC", uploadedBy);

            JSONObject payload = buildDataResponse(qp.periodCode, false);
            payload.put("status", "SUCCESS");
            payload.put("message", String.format(
                "Đã đồng bộ từ Dashboard QA (%s): %d/%d KPI được cập nhật (%.2f%%).",
                qp.label, updatedKpis, totalKpis, rec.updateRate.doubleValue()
            ));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error syncing D8.04 from Dashboard QA", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đồng bộ Dashboard QA: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. GET /kpi/d804/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false, defaultValue = "false") boolean exactPeriod) {
        JSONObject res = new JSONObject();
        try {
            QuarterPeriod qp = parseQuarterPeriodFromString(period);
            String targetPeriod = qp != null ? qp.periodCode : period;
            JSONObject payload = buildDataResponse(targetPeriod, exactPeriod);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error fetching D8.04 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi tải dữ liệu KPI D8.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 6. DELETE /kpi/d804/data?period=...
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
                res.put("message", "Thiếu tham số kỳ báo cáo (period) cần xóa.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            QuarterPeriod qp = parseQuarterPeriodFromString(period);
            String targetCode = qp != null ? qp.periodCode : period.trim();

            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches("D8.04", targetCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName, () -> ensureLegacySeededD804(targetCode),
                    () -> { deleteExistingPeriodRows(targetCode); unlockKpiDataPoint(qp); invalidateKpiCache(); },
                    () -> buildDataResponse(targetCode, true));
            }

            int deleted = deleteExistingPeriodRows(targetCode);
            unlockKpiDataPoint(qp);
            invalidateKpiCache();

            JSONObject payload = buildDataResponse(targetCode, true);
            payload.put("status", "SUCCESS");
            payload.put("deleted_count", deleted);
            payload.put("message", String.format(
                "Đã xóa dữ liệu thủ công KPI D8.04 kỳ %s và mở khóa đồng bộ tự động.",
                KpiPeriodValidationHelper.formatDisplayLabel(targetCode)
            ));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error deleting D8.04 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu KPI D8.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchD804(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        QuarterPeriod qp = resolveDefaultQuarter(period);
        return batchLedgerService.executeDeleteSingleBatch("D8.04", qp.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededD804(qp.periodCode),
            outcome -> recomputeD804FromActiveBatches(qp, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(qp.periodCode, false));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchD804(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        QuarterPeriod qp = resolveDefaultQuarter(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null);
        return batchLedgerService.executeRenameBatch("D8.04", qp.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(qp.periodCode, false));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchD804(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        QuarterPeriod qp = resolveDefaultQuarter(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("D8.04", qp.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO,
            body, outcome -> recomputeD804FromActiveBatches(qp, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(qp.periodCode, false));
    }

    private void ensureLegacySeededD804(String periodCode) {
        if (batchLedgerService == null || periodCode == null || periodCode.isBlank()) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, updated_kpis, total_kpis, update_rate, source_mode, file_name, uploaded_by, batch_id " +
                "FROM dbo.kpi_d804_dashboard_update_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int upd = r.get("updated_kpis") instanceof Number ? ((Number) r.get("updated_kpis")).intValue() : 0;
            int tot = r.get("total_kpis") instanceof Number ? ((Number) r.get("total_kpis")).intValue() : 0;
            double rate = r.get("update_rate") instanceof Number ? ((Number) r.get("update_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("D8.04", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_D804_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) upd, (double) tot, rate, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                null, r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededD804 notice: {}", e.getMessage()); }
    }

    private void recomputeD804FromActiveBatches(QuarterPeriod qp, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            deleteExistingPeriodRows(qp.periodCode);
            unlockKpiDataPoint(qp);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        SummaryRow rec = new SummaryRow();
        rec.period = qp;
        rec.rowOrder = 1;
        rec.updatedKpis = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        rec.totalKpis = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        rec.updateRate = computeRate(rec.updatedKpis, rec.totalKpis);
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        upsertSummaryRow(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        String syncNote = String.format(
            "[Từ \"%s\"]: Quý %d/%d — %d/%d KPI được cập nhật trên Dashboard QA (%.2f%%).",
            rec.fileName, qp.quarterNum, qp.reportYear, rec.updatedKpis, rec.totalKpis, rec.updateRate.doubleValue()
        );
        syncToKpiDataPoints(qp, rec.updateRate, syncNote, "EXCEL_UPLOAD");
        invalidateKpiCache();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private void upsertSummaryRow(SummaryRow rec, String sourceMode, Integer uploadedBy) {
        deleteExistingPeriodRows(rec.period.periodCode);
        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_d804_dashboard_update_summary " +
            "(period_code, quarter_num, report_year, report_period_label, row_order, " +
            " updated_kpis, total_kpis, update_rate, source_mode, validation_status, " +
            " file_name, uploaded_by, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?)",
            toNVarChar(rec.period.periodCode),
            rec.period.quarterNum,
            rec.period.reportYear,
            toNVarChar(rec.period.label),
            rec.rowOrder,
            rec.updatedKpis,
            rec.totalKpis,
            rec.updateRate,
            toNVarChar(sourceMode),
            toNVarChar(rec.fileName),
            uploadedBy,
            toNVarChar(rec.batchId)
        );
    }

    private int deleteExistingPeriodRows(String periodCode) {
        String targetKey = KpiPeriodValidationHelper.canonicalKey(periodCode);
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT id, period_code FROM dbo.kpi_d804_dashboard_update_summary"
        );
        int deleted = 0;
        for (Map<String, Object> row : existing) {
            String rowCode = Objects.toString(row.get("period_code"), "");
            if (rowCode.equalsIgnoreCase(periodCode)
                    || (!targetKey.isEmpty() && targetKey.equals(KpiPeriodValidationHelper.canonicalKey(rowCode)))) {
                deleted += jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_d804_dashboard_update_summary WHERE id = ?",
                    row.get("id")
                );
            }
        }
        return deleted;
    }

    private Integer resolvePeriodId(QuarterPeriod qp) {
        if (qp == null) return null;
        try {
            List<Integer> ids = jdbcTemplate.query(
                "SELECT TOP 1 period_id FROM dbo.period_instances " +
                "WHERE period_code IN (?, ?, ?) ORDER BY period_id DESC",
                (rs, rowNum) -> rs.getInt("period_id"),
                qp.periodCode, qp.shortCode, qp.label
            );
            if (!ids.isEmpty()) return ids.get(0);
        } catch (Exception ignored) {}
        return null;
    }

    private void syncToKpiDataPoints(QuarterPeriod qp, BigDecimal actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'D8.04' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignored) {}

            if (kpiId == null) {
                log.warn("KPI definition D8.04 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = resolvePeriodId(qp);
            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for D8.04.", qp.periodCode);
                return;
            }

            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiD804Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, toNVarChar(notes), toNVarChar(entrySource), dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiD804Controller', 1)",
                    kpiId, periodId, actualValue, toNVarChar(notes), toNVarChar(entrySource)
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI D8.04 ({}) to kpi_data_points: {}", qp.periodCode, e.getMessage());
        }
    }

    private void unlockKpiDataPoint(QuarterPeriod qp) {
        if (qp == null) return;
        try {
            Integer kpiId = jdbcTemplate.queryForObject(
                "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'D8.04' AND (is_deleted = 0 OR is_deleted IS NULL)",
                Integer.class
            );
            Integer periodId = resolvePeriodId(qp);
            if (kpiId != null && periodId != null) {
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET is_auto_locked = 0, updated_at = GETDATE() " +
                    "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL AND updated_by_system = 'KpiD804Controller'",
                    kpiId, periodId
                );
            }
        } catch (Exception ignored) {}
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
        res.put("kpi_code", "D8.04");
        res.put("active_period", targetPeriod != null ? targetPeriod : JSONObject.NULL);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, quarter_num, report_year, report_period_label, row_order, " +
            "updated_kpis, total_kpis, update_rate, source_mode, validation_status, " +
            "file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_d804_dashboard_update_summary " +
            "ORDER BY report_year DESC, quarter_num DESC, id DESC"
        );

        String targetKey = targetPeriod != null ? KpiPeriodValidationHelper.canonicalKey(targetPeriod) : "";
        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            int qNum = row.get("quarter_num") != null ? ((Number) row.get("quarter_num")).intValue() : 0;
            int yr = row.get("report_year") != null ? ((Number) row.get("report_year")).intValue() : 0;
            String label = Objects.toString(row.get("report_period_label"), qNum > 0 && yr > 0 ? ("Q" + qNum + "/" + yr) : pCode);
            int updated = row.get("updated_kpis") != null ? ((Number) row.get("updated_kpis")).intValue() : 0;
            int total = row.get("total_kpis") != null ? ((Number) row.get("total_kpis")).intValue() : 0;
            double rate = row.get("update_rate") != null ? ((Number) row.get("update_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("quarter_num", qNum);
            jo.put("quarter", qNum > 0 ? ("Q" + qNum) : "");
            jo.put("report_year", yr);
            jo.put("report_period_label", label);
            jo.put("row_order", row.get("row_order"));
            jo.put("updated_kpis", updated);
            jo.put("total_kpis", total);
            jo.put("update_rate", rate);
            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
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
            double rateVal = selected.getDouble("update_rate");
            int updated = selected.getInt("updated_kpis");
            int total = selected.getInt("total_kpis");
            int qNum = selected.optInt("quarter_num", 0);
            int yr = selected.optInt("report_year", 0);
            String label = selected.getString("report_period_label");
            String sourceMode = selected.optString("source_mode", "EXCEL_UPLOAD");
            String fileName = selected.optString("file_name", "");

            res.put("active_period", selected.getString("period_code"));
            res.put("active_row", selected);
            res.put("active_report_label", label);
            res.put("active_value", rateVal);
            res.put("file_name", fileName);
            res.put("uploaded_at", selected.optString("uploaded_at", ""));
            res.put("batch_id", selected.optString("batch_id", ""));
            String prefix = "EXCEL_UPLOAD".equals(sourceMode) && !fileName.isEmpty()
                    ? String.format("[Từ tệp \"%s\"]", fileName)
                    : ("DASHBOARD_SYNC".equals(sourceMode) ? "[Đồng bộ Dashboard QA]" : "[Nhập trực tiếp D8.04]");
            res.put("calc_note", String.format(
                "%s: Quý %d/%d — %d/%d KPI được cập nhật trên Dashboard QA (%.2f%%).",
                prefix, qNum, yr, updated, total, rateVal
            ));
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_report_label", targetPeriod != null ? KpiPeriodValidationHelper.formatDisplayLabel(targetPeriod) : "");
            res.put("active_value", JSONObject.NULL);
        }

        if (batchLedgerService != null) {
            String effectivePeriod = selected != null ? selected.optString("period_code", targetPeriod) : targetPeriod;
            if (effectivePeriod != null && !effectivePeriod.isBlank()) {
                ensureLegacySeededD804(effectivePeriod);
                batchLedgerService.appendBatchFieldsToDataResponse(res, "D8.04", effectivePeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
            }
        }

        return res;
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

    private Integer parseInteger(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC) {
                double d = cell.getNumericCellValue();
                if (d != Math.floor(d)) return null;
                return (int) Math.round(d);
            }
            if (cell.getCellType() == CellType.FORMULA) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv != null && cv.getCellType() == CellType.NUMERIC) {
                    double d = cv.getNumberValue();
                    if (d != Math.floor(d)) return null;
                    return (int) Math.round(d);
                }
            }
            String s = getCellString(cell, evaluator).replace(",", "").replace(" ", "").trim();
            if (s.isEmpty()) return null;
            BigDecimal bd = new BigDecimal(s);
            if (bd.stripTrailingZeros().scale() > 0) return null;
            return bd.intValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    private Integer parseIntObj(Object val) {
        if (val == null) return null;
        if (val instanceof Number) {
            return ((Number) val).intValue();
        }
        String s = String.valueOf(val).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
