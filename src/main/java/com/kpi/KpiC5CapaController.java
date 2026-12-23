package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.*;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiC5CapaController - REST endpoints for the three CAPA KPIs sharing ONE template:
 *  - C5.01 Số CAPA được mở mỗi năm            = tổng số hồ sơ CAPA mở trong kỳ
 *  - C5.02 Tỷ lệ CAPA khép vòng đúng hạn      = CAPA hoàn thành đúng hạn / tổng CAPA x 100
 *  - C5.03 Tỷ lệ đề xuất cải tiến được duyệt  = CAPA được duyệt / tổng CAPA x 100
 * Supports Excel upload (CAPA detail list and/or summary sheet) and direct manual entry.
 * Tables are created by migration V67 (dbo.kpi_c5_capa_summary, dbo.kpi_c5_capa_details).
 */
@RestController
@RequestMapping({"/api/kpi/c5capa", "/kpi/c5capa"})
public class KpiC5CapaController {

    private static final Logger log = LoggerFactory.getLogger(KpiC5CapaController.class);
    private static final String TEMPLATE_FILENAME = "mau_c501_c503_capa.xlsx";
    private static final DateTimeFormatter DISPLAY_DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final List<DateTimeFormatter> PARSE_DATE_FMTS = List.of(
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("dd-MM-yyyy"),
        DateTimeFormatter.ofPattern("d-M-yyyy"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd"),
        DateTimeFormatter.ofPattern("dd.MM.yyyy"),
        DateTimeFormatter.ofPattern("d.M.yyyy")
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void initTable() {
        // Tables are managed via migration V67__create_kpi_c5_capa_tables.sql.
    }

    // ------------------------------------------------------------------ models
    private static class PeriodInfo {
        final String periodCode;
        final String label;
        PeriodInfo(String periodCode, String label) { this.periodCode = periodCode; this.label = label; }
    }

    private static class SummaryRow {
        int rowOrder;
        String periodCode;
        String label;
        int total;
        int onTime;
        int late;
        int open;
        int approved;
        double onTimeRate;
        double approvalRate;
        String sourceMode = "EXCEL_UPLOAD";
        String notes;
        String fileName;
        String batchId;
    }

    private static class DetailRow {
        int rowOrder;
        String periodCode;
        String label;
        String capaCode;
        String title;
        String ownerUnit;
        LocalDate openedDate;
        LocalDate dueDate;
        LocalDate completedDate;
        String approvalStatus;
        boolean approved;
        String completionStatus;
        boolean onTime;
        Integer daysDiff;
        String notes;
        String batchId;
    }

    // ----------------------------------------------------------------- helpers
    private PeriodInfo normalizePeriod(String raw, String fallback) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallback;
        if (candidate == null || candidate.trim().isEmpty()) {
            String yr = String.valueOf(Year.now().getValue());
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }
        String clean = candidate.trim();
        Matcher sy = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (sy.find()) {
            String v = sy.group(1) + "-" + sy.group(2);
            return new PeriodInfo("SCHOOLYEAR_" + v, v);
        }
        Matcher yr = Pattern.compile("(20\\d{2}|19\\d{2})").matcher(clean);
        if (yr.find()) {
            return new PeriodInfo("ANNUAL_" + yr.group(1), yr.group(1));
        }
        return new PeriodInfo(clean.toUpperCase(Locale.ROOT), clean);
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd').replace('Đ', 'D')
                .toLowerCase(Locale.ROOT).trim();
    }

    private double rate(int num, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((num * 100.0) / total).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private String parseApproval(String raw) {
        String n = normalizeText(raw);
        if (n.isEmpty()) return "PENDING";
        if (n.contains("tu choi") || n.contains("reject")) return "REJECTED";
        if (n.contains("chua") || n.contains("cho") || n.contains("pending")) return "PENDING";
        if (n.contains("duyet") || n.contains("approved") || n.equals("x") || n.equals("co")) return "APPROVED";
        return "PENDING";
    }

    private void finalizeRates(SummaryRow s) {
        s.onTimeRate = rate(s.onTime, s.total);
        s.approvalRate = rate(s.approved, s.total);
    }

    // ------------------------------------------------------------ 1. template
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] paths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            byte[] data = null;
            for (String p : paths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    data = Files.readAllBytes(Paths.get(p));
                    break;
                }
            }
            if (data == null) data = fallbackTemplate();

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading C5.01-C5.03 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] fallbackTemplate() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet ws = wb.createSheet("Danh sach CAPA");
            ws.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI C5.01 – C5.02 – C5.03: DANH SÁCH HỒ SƠ CAPA");
            Row h = ws.createRow(3);
            String[] heads = {"STT", "Năm / Kỳ (*)", "Mã CAPA", "Tên / nội dung CAPA (*)", "Đơn vị chủ trì",
                "Ngày mở CAPA", "Hạn hoàn thành (*)", "Ngày hoàn thành thực tế", "Trạng thái phê duyệt (*)",
                "Trạng thái hoàn thành"};
            for (int i = 0; i < heads.length; i++) h.createCell(i).setCellValue(heads[i]);
            XSSFSheet sm = wb.createSheet("Tong hop");
            Row sh = sm.createRow(3);
            String[] sheads = {"STT", "Năm / Kỳ (*)", "Tổng số CAPA mở (C5.01)", "CAPA hoàn thành đúng hạn",
                "CAPA hoàn thành trễ hạn", "CAPA chưa hoàn thành", "Tỷ lệ khép vòng đúng hạn % (C5.02)",
                "CAPA được duyệt", "Tỷ lệ đề xuất được duyệt % (C5.03)"};
            for (int i = 0; i < sheads.length; i++) sh.createCell(i).setCellValue(sheads[i]);
            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------- 2. upload
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy) {

        JSONObject result = new JSONObject();
        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();
        PeriodInfo defaultPeriod = normalizePeriod(period, null);

        try (InputStream is = file.getInputStream(); Workbook workbook = WorkbookFactory.create(is)) {
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet detailSheet = findDetailSheet(workbook);
            Sheet summarySheet = findSummarySheet(workbook, detailSheet);

            Map<String, List<DetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> errors = new ArrayList<>();

            if (detailSheet != null) {
                parseDetailSheet(detailSheet, evaluator, defaultPeriod, batchId, detailsByPeriod, periodMeta, errors);
            }
            if (!errors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", errors.subList(0, Math.min(3, errors.size()))));
                return ResponseEntity.badRequest().body(result.toString());
            }

            Map<String, SummaryRow> fromSheet = new LinkedHashMap<>();
            if (summarySheet != null) {
                parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, fromSheet, periodMeta);
            }

            Map<String, SummaryRow> finals = new LinkedHashMap<>();
            int order = 1;

            for (Map.Entry<String, List<DetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<DetailRow> deduped = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                int onTime = 0, late = 0, open = 0, approved = 0;

                for (DetailRow d : entry.getValue()) {
                    String key = d.capaCode != null && !d.capaCode.trim().isEmpty()
                            ? "C|" + d.capaCode.trim().toUpperCase(Locale.ROOT)
                            : "T|" + normalizeText(d.ownerUnit) + "|" + normalizeText(d.title);
                    if (!seen.add(key)) continue;
                    deduped.add(d);
                    if ("ON_TIME".equals(d.completionStatus)) onTime++;
                    else if ("LATE".equals(d.completionStatus)) late++;
                    else open++;
                    if (d.approved) approved++;
                }
                entry.setValue(deduped);
                if (deduped.isEmpty()) continue;

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                SummaryRow s = new SummaryRow();
                s.rowOrder = order++;
                s.periodCode = pCode;
                s.label = pi.label;
                s.total = deduped.size();
                s.onTime = onTime;
                s.late = late;
                s.open = open;
                s.approved = approved;
                finalizeRates(s);
                s.fileName = originalFilename;
                s.batchId = batchId;
                SummaryRow note = fromSheet.get(pCode);
                s.notes = (note != null && note.notes != null && !note.notes.isEmpty())
                        ? note.notes
                        : String.format("Tổng hợp từ %d hồ sơ CAPA (%d hoàn thành đúng hạn, %d trễ hạn, %d chưa hoàn thành, %d được duyệt).",
                            s.total, s.onTime, s.late, s.open, s.approved);
                finals.put(pCode, s);
            }

            for (Map.Entry<String, SummaryRow> e : fromSheet.entrySet()) {
                SummaryRow c = e.getValue();
                if (!finals.containsKey(e.getKey()) && (c.total > 0 || c.onTime > 0 || c.approved > 0)) {
                    c.rowOrder = order++;
                    finals.put(e.getKey(), c);
                }
            }

            if (finals.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ trong tệp Excel. Vui lòng điền ít nhất 1 hồ sơ CAPA ở sheet \"Danh sach CAPA\" hoặc số liệu > 0 ở sheet \"Tong hop\".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> uploadedPeriods = new LinkedHashSet<>();
            uploadedPeriods.addAll(detailsByPeriod.keySet());
            uploadedPeriods.addAll(finals.keySet());
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, uploadedPeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            int detailCount = 0;
            for (Map.Entry<String, SummaryRow> entry : finals.entrySet()) {
                String pCode = entry.getKey();
                SummaryRow s = entry.getValue();

                jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pCode);
                insertSummary(s, uploadedBy);

                List<DetailRow> list = detailsByPeriod.get(pCode);
                if (list != null && !list.isEmpty()) {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pCode);
                    insertDetails(list);
                    detailCount += list.size();
                }

                String srcNote = String.format(
                    "[Từ tệp \"%s\"]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                    originalFilename, s.label, s.total, s.onTime, s.total, s.onTimeRate, s.approved, s.total, s.approvalRate);
                syncAll(s, srcNote, "EXCEL_UPLOAD");
            }

            String target = defaultPeriod.periodCode;
            if (!finals.containsKey(target)) target = finals.keySet().iterator().next();

            JSONObject res = buildDataResponse(target);
            res.put("status", "SUCCESS");
            res.put("message", String.format("Đã tải lên thành công %d kỳ báo cáo (%d hồ sơ CAPA chi tiết).", finals.size(), detailCount));
            res.put("parsed_period_count", finals.size());
            res.put("parsed_detail_count", detailCount);
            return ResponseEntity.ok(res.toString());

        } catch (Exception e) {
            log.error("Error parsing C5.01-C5.03 Excel file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi đọc tệp Excel CAPA: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    private void insertSummary(SummaryRow s, Integer uploadedBy) {
        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_c5_capa_summary " +
            "(period_code, report_period_label, row_order, total_capa_opened, completed_on_time_count, completed_late_count, " +
            "open_count, on_time_rate, approved_count, approval_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
            s.periodCode, s.label, s.rowOrder, s.total, s.onTime, s.late, s.open, s.onTimeRate,
            s.approved, s.approvalRate, s.sourceMode, s.notes, s.fileName, uploadedBy, s.batchId);
    }

    private void insertDetails(List<DetailRow> list) {
        jdbcTemplate.batchUpdate(
            "INSERT INTO dbo.kpi_c5_capa_details " +
            "(period_code, report_period_label, row_order, capa_code, capa_title, owner_unit, opened_date, due_date, completed_date, " +
            "approval_status, is_approved, completion_status, is_on_time, days_diff, notes, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    DetailRow d = list.get(i);
                    ps.setString(1, d.periodCode);
                    ps.setString(2, d.label);
                    ps.setInt(3, d.rowOrder);
                    setNullableString(ps, 4, d.capaCode);
                    ps.setString(5, d.title);
                    setNullableString(ps, 6, d.ownerUnit);
                    setNullableDate(ps, 7, d.openedDate);
                    ps.setDate(8, Date.valueOf(d.dueDate));
                    setNullableDate(ps, 9, d.completedDate);
                    ps.setString(10, d.approvalStatus);
                    ps.setBoolean(11, d.approved);
                    ps.setString(12, d.completionStatus);
                    ps.setBoolean(13, d.onTime);
                    if (d.daysDiff != null) ps.setInt(14, d.daysDiff); else ps.setNull(14, Types.INTEGER);
                    setNullableString(ps, 15, d.notes);
                    ps.setString(16, d.batchId);
                }
                @Override
                public int getBatchSize() { return list.size(); }
            });
    }

    // ----------------------------------------------------------------- 3. save
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject p = new JSONObject(body);
            PeriodInfo pi = normalizePeriod(p.optString("period", null), null);

            Integer total = optInt(p, "total_capa_opened");
            Integer onTime = optInt(p, "completed_on_time_count");
            Integer late = optInt(p, "completed_late_count");
            Integer approved = optInt(p, "approved_count");

            if (total == null) {
                return bad(result, "Vui lòng nhập Tổng số CAPA mở trong kỳ (C5.01).");
            }
            if (total < 0 || (onTime != null && onTime < 0) || (late != null && late < 0) || (approved != null && approved < 0)) {
                return bad(result, "Số lượng CAPA không được nhỏ hơn 0.");
            }
            int ot = onTime != null ? onTime : 0;
            int lt = late != null ? late : 0;
            int ap = approved != null ? approved : 0;
            if (ot + lt > total) {
                return bad(result, "Tổng CAPA hoàn thành (đúng hạn + trễ hạn) không được lớn hơn tổng số CAPA mở.");
            }
            if (ap > total) {
                return bad(result, "Số CAPA được duyệt không được lớn hơn tổng số CAPA mở.");
            }

            SummaryRow s = new SummaryRow();
            s.rowOrder = 1;
            s.periodCode = pi.periodCode;
            s.label = pi.label;
            s.total = total;
            s.onTime = ot;
            s.late = lt;
            s.open = total - ot - lt;
            s.approved = ap;
            finalizeRates(s);
            s.sourceMode = "MANUAL_DIRECT";
            String notes = p.optString("notes", "").trim();
            s.notes = notes.isEmpty()
                    ? String.format("Nhập trực tiếp: %d CAPA mở; %d đúng hạn; %d được duyệt.", total, ot, ap)
                    : notes;
            s.fileName = "Nhập trực tiếp";
            s.batchId = UUID.randomUUID().toString();
            Integer uploadedBy = optInt(p, "uploaded_by");

            jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
            if (p.optBoolean("clear_details", false)) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pi.periodCode);
            }
            insertSummary(s, uploadedBy);

            String srcNote = String.format(
                "[Nhập trực tiếp]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                pi.label, total, ot, total, s.onTimeRate, ap, total, s.approvalRate);
            syncAll(s, srcNote, "MANUAL");

            JSONObject res = buildDataResponse(pi.periodCode);
            res.put("status", "SUCCESS");
            res.put("message", "Đã lưu số liệu KPI C5.01 – C5.03 thành công.");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error saving C5.01-C5.03 manual data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu số liệu CAPA: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    private ResponseEntity<String> bad(JSONObject result, String msg) {
        result.put("status", "ERROR");
        result.put("message", msg);
        return ResponseEntity.badRequest().body(result.toString());
    }

    private Integer optInt(JSONObject o, String key) {
        return o.has(key) && !o.isNull(key) && !o.optString(key, "").trim().isEmpty() ? o.getInt(key) : null;
    }

    // ------------------------------------------------------------------ 4. get
    @GetMapping("/data")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            JSONObject res = buildDataResponse(pi.periodCode);
            res.put("status", "SUCCESS");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error retrieving C5.01-C5.03 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể tải dữ liệu CAPA: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // --------------------------------------------------------------- 5. delete
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(@RequestParam("period") String period) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            int d = jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pi.periodCode);
            int s = jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
            res.put("status", "SUCCESS");
            res.put("period_code", pi.periodCode);
            res.put("deleted_summaries", s);
            res.put("deleted_details", d);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting C5.01-C5.03 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu CAPA: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // ------------------------------------------------------------ sheet parsing
    private Sheet findDetailSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            String n = normalizeText(s.getSheetName());
            if (n.contains("huong dan") || n.contains("tong hop")) continue;
            if (n.contains("capa") || n.contains("danh sach") || n.contains("chi tiet")) return s;
        }
        if (wb.getNumberOfSheets() > 0) {
            Sheet first = wb.getSheetAt(0);
            if (hasHeader(first, "ma capa", "han hoan thanh", "phe duyet")) return first;
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook wb, Sheet detail) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            if (s == detail) continue;
            String n = normalizeText(s.getSheetName());
            if (n.contains("tong hop") || n.contains("summary")) return s;
        }
        return null;
    }

    private boolean hasHeader(Sheet sheet, String... keywords) {
        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < Math.min(15, Math.max(0, row.getLastCellNum())); c++) {
                Cell cell = row.getCell(c);
                if (cell != null) sb.append(' ').append(normalizeText(cell.toString()));
            }
            String line = sb.toString();
            for (String kw : keywords) if (line.contains(kw)) return true;
        }
        return false;
    }

    private void parseDetailSheet(Sheet sheet, FormulaEvaluator ev, PeriodInfo defaultPeriod, String batchId,
                                  Map<String, List<DetailRow>> byPeriod, Map<String, PeriodInfo> meta, List<String> errors) {
        int headerRow = -1;
        int cStt = 0, cPeriod = 1, cCode = 2, cTitle = 3, cOwner = 4, cOpened = 5, cDue = 6, cDone = 7, cApproval = 8, cNotes = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasDue = false, hasApproval = false;
            for (int c = 0; c < Math.min(15, Math.max(0, row.getLastCellNum())); c++) {
                String t = normalizeText(cellString(row.getCell(c), ev));
                if (t.contains("han hoan thanh")) hasDue = true;
                if (t.contains("phe duyet")) hasApproval = true;
            }
            if (hasDue && hasApproval) {
                headerRow = r;
                for (int c = 0; c < Math.min(15, Math.max(0, row.getLastCellNum())); c++) {
                    String h = normalizeText(cellString(row.getCell(c), ev));
                    if (h.equals("stt")) cStt = c;
                    else if (h.contains("ma capa")) cCode = c;
                    else if (h.contains("ngay mo")) cOpened = c;
                    else if (h.contains("ngay hoan thanh")) cDone = c;
                    else if (h.contains("han hoan thanh")) cDue = c;
                    else if (h.contains("phe duyet")) cApproval = c;
                    else if (h.contains("trang thai")) { /* computed column - ignored */ }
                    else if (h.contains("don vi")) cOwner = c;
                    else if (h.contains("ten") || h.contains("noi dung")) cTitle = c;
                    else if (h.startsWith("nam") || h.startsWith("ky")) cPeriod = c;
                    else if (h.contains("ghi chu")) cNotes = c;
                }
                break;
            }
        }
        if (headerRow < 0) headerRow = 3;

        for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String title = cellString(row.getCell(cTitle), ev);
            String code = cellString(row.getCell(cCode), ev);
            if (title.isEmpty() && code.isEmpty()) continue;

            LocalDate due = parseDate(row.getCell(cDue), ev);
            if (due == null) {
                errors.add(String.format("Dòng %d (\"%s\"): thiếu hoặc sai định dạng 'Hạn hoàn thành' (dd/MM/yyyy).",
                        r + 1, !title.isEmpty() ? title : code));
                continue;
            }
            LocalDate done = parseDate(row.getCell(cDone), ev);
            String rawPeriod = cellString(row.getCell(cPeriod), ev);
            PeriodInfo pi = rawPeriod.isEmpty() ? defaultPeriod : normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            meta.putIfAbsent(pi.periodCode, pi);

            DetailRow d = new DetailRow();
            Integer stt = parseNonNegativeInt(row.getCell(cStt), ev);
            d.rowOrder = stt != null ? stt : (r - headerRow);
            d.periodCode = pi.periodCode;
            d.label = pi.label;
            d.capaCode = code;
            d.title = !title.isEmpty() ? title : ("CAPA " + code);
            d.ownerUnit = cellString(row.getCell(cOwner), ev);
            d.openedDate = parseDate(row.getCell(cOpened), ev);
            d.dueDate = due;
            d.completedDate = done;
            d.approvalStatus = parseApproval(cellString(row.getCell(cApproval), ev));
            d.approved = "APPROVED".equals(d.approvalStatus);
            d.notes = cNotes >= 0 ? cellString(row.getCell(cNotes), ev) : "";
            d.batchId = batchId;

            if (done == null) {
                d.completionStatus = "OPEN";
                d.onTime = false;
            } else {
                int diff = (int) ChronoUnit.DAYS.between(done, due);
                d.daysDiff = diff;
                d.onTime = diff >= 0;
                d.completionStatus = d.onTime ? "ON_TIME" : "LATE";
            }
            byPeriod.computeIfAbsent(pi.periodCode, k -> new ArrayList<>()).add(d);
        }
    }

    private void parseSummarySheet(Sheet sheet, FormulaEvaluator ev, PeriodInfo defaultPeriod, String fileName, String batchId,
                                   Map<String, SummaryRow> out, Map<String, PeriodInfo> meta) {
        int headerRow = -1;
        int cPeriod = 1, cTotal = 2, cOnTime = 3, cLate = 4, cOpen = 5, cApproved = 7, cNote = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < Math.min(14, Math.max(0, row.getLastCellNum())); c++) {
                String t = normalizeText(cellString(row.getCell(c), ev));
                if (t.contains("tong so capa") || t.contains("c5.01")) { headerRow = r; break; }
            }
            if (headerRow >= 0) {
                for (int c = 0; c < Math.min(14, Math.max(0, row.getLastCellNum())); c++) {
                    String h = normalizeText(cellString(row.getCell(c), ev));
                    if (h.contains("ty le")) continue;
                    if (h.startsWith("nam") || h.startsWith("ky")) cPeriod = c;
                    else if (h.contains("tong")) cTotal = c;
                    else if (h.contains("dung han")) cOnTime = c;
                    else if (h.contains("tre han")) cLate = c;
                    else if (h.contains("chua hoan thanh")) cOpen = c;
                    else if (h.contains("duoc duyet")) cApproved = c;
                    else if (h.contains("ghi chu")) cNote = c;
                }
                break;
            }
        }
        if (headerRow < 0) headerRow = 3;

        for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            String rawPeriod = cellString(row.getCell(cPeriod), ev);
            if (rawPeriod.isEmpty()) continue;

            Integer total = parseNonNegativeInt(row.getCell(cTotal), ev);
            Integer onTime = parseNonNegativeInt(row.getCell(cOnTime), ev);
            Integer late = parseNonNegativeInt(row.getCell(cLate), ev);
            Integer open = parseNonNegativeInt(row.getCell(cOpen), ev);
            Integer approved = parseNonNegativeInt(row.getCell(cApproved), ev);

            int ot = onTime != null ? onTime : 0;
            int lt = late != null ? late : 0;
            int op = open != null ? open : 0;
            int ap = approved != null ? approved : 0;
            int tot = total != null ? Math.max(total, ot + lt + op) : (ot + lt + op);
            if (open == null) op = tot - ot - lt;
            if (ap > tot) ap = tot;

            PeriodInfo pi = normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            meta.putIfAbsent(pi.periodCode, pi);

            SummaryRow s = new SummaryRow();
            s.periodCode = pi.periodCode;
            s.label = pi.label;
            s.total = tot;
            s.onTime = ot;
            s.late = lt;
            s.open = op;
            s.approved = ap;
            finalizeRates(s);
            s.notes = cNote >= 0 ? cellString(row.getCell(cNote), ev) : "";
            s.fileName = fileName;
            s.batchId = batchId;
            out.put(pi.periodCode, s);
        }
    }

    // ---------------------------------------------------------- response build
    private JSONObject summaryJson(Map<String, Object> row) {
        JSONObject jo = new JSONObject();
        int total = num(row.get("total_capa_opened"));
        int onTime = num(row.get("completed_on_time_count"));
        int approved = num(row.get("approved_count"));
        jo.put("id", row.get("id"));
        jo.put("period_code", Objects.toString(row.get("period_code"), ""));
        jo.put("report_period_label", Objects.toString(row.get("report_period_label"), ""));
        jo.put("row_order", row.get("row_order"));
        jo.put("total_capa_opened", total);
        jo.put("completed_on_time_count", onTime);
        jo.put("completed_late_count", num(row.get("completed_late_count")));
        jo.put("open_count", num(row.get("open_count")));
        jo.put("on_time_rate", row.get("on_time_rate") != null ? ((Number) row.get("on_time_rate")).doubleValue() : rate(onTime, total));
        jo.put("approved_count", approved);
        jo.put("approval_rate", row.get("approval_rate") != null ? ((Number) row.get("approval_rate")).doubleValue() : rate(approved, total));
        jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
        jo.put("notes", Objects.toString(row.get("notes"), ""));
        jo.put("file_name", Objects.toString(row.get("file_name"), ""));
        jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
        jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
        return jo;
    }

    private int num(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "C5.01-C5.03");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_capa_opened, completed_on_time_count, " +
            "completed_late_count, open_count, on_time_rate, approved_count, approval_rate, source_mode, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_c5_capa_summary ORDER BY report_period_label ASC, id ASC");

        JSONArray rows = new JSONArray();
        JSONObject active = null, latest = null;
        PeriodInfo target = normalizePeriod(targetPeriod, null);

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = summaryJson(row);
            rows.put(jo);
            String pCode = jo.getString("period_code");
            String label = jo.getString("report_period_label");
            if (pCode.equalsIgnoreCase(targetPeriod) || pCode.equalsIgnoreCase(target.periodCode)
                    || (!label.isEmpty() && targetPeriod.contains(label))) {
                active = jo;
            }
            latest = jo;
        }
        res.put("rows", rows);

        JSONObject selected = active != null ? active : latest;
        JSONArray details = new JSONArray();
        if (selected != null) {
            res.put("active_row", selected);
            res.put("active_report_label", selected.getString("report_period_label"));
            res.put("active_value_c501", selected.getInt("total_capa_opened"));
            res.put("active_value_c502", selected.getDouble("on_time_rate"));
            res.put("active_value_c503", selected.getDouble("approval_rate"));
            res.put("active_value", selected.getInt("total_capa_opened"));

            String srcMode = selected.optString("source_mode", "EXCEL_UPLOAD");
            String prefix = "MANUAL_DIRECT".equalsIgnoreCase(srcMode)
                    ? "Nhập trực tiếp"
                    : ("Từ tệp \"" + selected.optString("file_name", "Excel") + "\"");
            res.put("calc_note", String.format(
                "[%s]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                prefix, selected.getString("report_period_label"),
                selected.getInt("total_capa_opened"),
                selected.getInt("completed_on_time_count"), selected.getInt("total_capa_opened"), selected.getDouble("on_time_rate"),
                selected.getInt("approved_count"), selected.getInt("total_capa_opened"), selected.getDouble("approval_rate")));

            List<Map<String, Object>> detailRows = jdbcTemplate.queryForList(
                "SELECT TOP 1000 id, period_code, report_period_label, row_order, capa_code, capa_title, owner_unit, " +
                "opened_date, due_date, completed_date, approval_status, is_approved, completion_status, is_on_time, days_diff, notes " +
                "FROM dbo.kpi_c5_capa_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
                selected.getString("period_code"));
            for (Map<String, Object> d : detailRows) {
                JSONObject dj = new JSONObject();
                dj.put("id", d.get("id"));
                dj.put("row_order", d.get("row_order"));
                dj.put("capa_code", Objects.toString(d.get("capa_code"), ""));
                dj.put("capa_title", Objects.toString(d.get("capa_title"), ""));
                dj.put("owner_unit", Objects.toString(d.get("owner_unit"), ""));
                dj.put("opened_date", formatSqlDate(d.get("opened_date")));
                dj.put("due_date", formatSqlDate(d.get("due_date")));
                dj.put("completed_date", formatSqlDate(d.get("completed_date")));
                dj.put("approval_status", Objects.toString(d.get("approval_status"), "PENDING"));
                dj.put("is_approved", toBool(d.get("is_approved")));
                dj.put("completion_status", Objects.toString(d.get("completion_status"), "OPEN"));
                dj.put("is_on_time", toBool(d.get("is_on_time")));
                dj.put("days_diff", d.get("days_diff") != null ? ((Number) d.get("days_diff")).intValue() : JSONObject.NULL);
                dj.put("notes", Objects.toString(d.get("notes"), ""));
                details.put(dj);
            }
        } else {
            res.put("active_value", JSONObject.NULL);
        }
        res.put("details", details);
        return res;
    }

    private boolean toBool(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        return o instanceof Number && ((Number) o).intValue() != 0;
    }

    private String formatSqlDate(Object val) {
        if (val == null) return "";
        if (val instanceof java.sql.Date sd) return sd.toLocalDate().format(DISPLAY_DATE_FMT);
        if (val instanceof LocalDate ld) return ld.format(DISPLAY_DATE_FMT);
        String s = val.toString().trim();
        if (s.length() >= 10) {
            try { return LocalDate.parse(s.substring(0, 10)).format(DISPLAY_DATE_FMT); } catch (Exception ignore) {}
        }
        return s;
    }

    // --------------------------------------------------- sync to kpi_data_points
    private void syncAll(SummaryRow s, String notes, String entrySource) {
        syncToKpiDataPoints("C5.01", s.periodCode, s.label, s.total, notes, entrySource);
        syncToKpiDataPoints("C5.02", s.periodCode, s.label, s.onTimeRate, notes, entrySource);
        syncToKpiDataPoints("C5.03", s.periodCode, s.label, s.approvalRate, notes, entrySource);
    }

    private void syncToKpiDataPoints(String kpiCode, String periodCode, String label, double value, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class, kpiCode);
            } catch (Exception ignore) {}
            if (kpiId == null) {
                log.warn("KPI definition {} not found; skipping kpi_data_points sync.", kpiCode);
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + label + "%");
            } catch (Exception ignore) {}
            if (periodId == null) {
                log.info("No matching period_id for {}; skipping kpi_data_points sync for {}.", periodCode, kpiCode);
                return;
            }

            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId);
            if (!existing.isEmpty()) {
                int dataId = ((Number) existing.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, " +
                    "updated_by_system = 'KpiC5CapaController', is_auto_locked = 1 WHERE data_id = ?",
                    value, notes, entrySource, dataId);
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) " +
                    "VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiC5CapaController', 1)",
                    kpiId, periodId, value, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI {} ({}) to kpi_data_points: {}", kpiCode, periodCode, e.getMessage());
        }
    }

    // ------------------------------------------------------------ cell helpers
    private void setNullableString(PreparedStatement ps, int idx, String v) throws SQLException {
        if (v == null || v.trim().isEmpty()) ps.setNull(idx, Types.NVARCHAR); else ps.setString(idx, v.trim());
    }

    private void setNullableDate(PreparedStatement ps, int idx, LocalDate d) throws SQLException {
        if (d == null) ps.setNull(idx, Types.DATE); else ps.setDate(idx, Date.valueOf(d));
    }

    private LocalDate parseDate(Cell cell, FormulaEvaluator ev) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            CellValue cv = ev.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double n = cv.getNumberValue();
                if (DateUtil.isValidExcelDate(n) && n >= 20000) return DateUtil.getLocalDateTime(n).toLocalDate();
                return null;
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().trim();
                if (s.isEmpty()) return null;
                if (s.length() > 10 && (s.charAt(10) == 'T' || s.charAt(10) == ' ')) s = s.substring(0, 10);
                for (DateTimeFormatter f : PARSE_DATE_FMTS) {
                    try { return LocalDate.parse(s, f); } catch (Exception ignore) {}
                }
            }
        } catch (Exception e) {
            log.debug("Could not parse date cell: {}", e.getMessage());
        }
        return null;
    }

    private String cellString(Cell cell, FormulaEvaluator ev) {
        if (cell == null) return "";
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate().format(DISPLAY_DATE_FMT);
            }
            CellValue cv = ev.evaluate(cell);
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

    private Integer parseNonNegativeInt(Cell cell, FormulaEvaluator ev) {
        if (cell == null) return null;
        try {
            CellValue cv = ev.evaluate(cell);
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
        } catch (Exception ignore) {}
        return null;
    }
}
