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

import java.io.ByteArrayInputStream;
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
    private static final String TEMPLATE_C501_FILENAME = "mau_c501_so_capa_mo.xlsx";
    private static final String TEMPLATE_C502_FILENAME = "mau_c502_capa_khep_vong_dung_han.xlsx";
    private static final String TEMPLATE_C503_FILENAME = "mau_c503_de_xuat_cai_tien_phe_duyet.xlsx";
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

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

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
        boolean explicitRow;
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

    private String normalizeKpiCode(String raw) {
        if (raw == null) return null;
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("C5.01".equals(u) || "C501".equals(u)) return "C5.01";
        if ("C5.02".equals(u) || "C502".equals(u)) return "C5.02";
        if ("C5.03".equals(u) || "C503".equals(u)) return "C5.03";
        return null;
    }

    private String separateTemplateFilename(String activeKpi) {
        if ("C5.03".equals(activeKpi)) return TEMPLATE_C503_FILENAME;
        if ("C5.02".equals(activeKpi)) return TEMPLATE_C502_FILENAME;
        return TEMPLATE_C501_FILENAME;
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

    // ---------------------------------------------------- 1b. separate template
    @GetMapping("/template/separate")
    public ResponseEntity<byte[]> downloadSeparateTemplate(
            @RequestParam(value = "kpi_code", required = false) String kpiCode) {
        try {
            String activeKpi = normalizeKpiCode(kpiCode);
            String targetFilename = separateTemplateFilename(activeKpi);
            String[] paths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + targetFilename,
                "public/templates/" + targetFilename
            };
            for (String p : paths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + targetFilename + "\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error downloading separate C5 CAPA template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] fallbackTemplate() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet ws = wb.createSheet("Danh sach CAPA");
            ws.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI C5.01 – C5.02 – C5.03: DANH SÁCH HỒ SƠ CAPA");
            Row h = ws.createRow(3);
            String[] heads = {"STT", "Năm / Kỳ", "Mã CAPA", "Tên / nội dung CAPA", "Đơn vị chủ trì",
                "Ngày mở CAPA", "Hạn hoàn thành", "Ngày hoàn thành thực tế", "Trạng thái phê duyệt",
                "Trạng thái hoàn thành"};
            for (int i = 0; i < heads.length; i++) h.createCell(i).setCellValue(heads[i]);
            XSSFSheet sm = wb.createSheet("Tong hop");
            Row sh = sm.createRow(3);
            String[] sheads = {"STT", "Năm / Kỳ", "Tổng số CAPA mở", "CAPA hoàn thành đúng hạn",
                "CAPA hoàn thành trễ hạn", "CAPA chưa hoàn thành", "Tỷ lệ khép vòng đúng hạn %",
                "CAPA được duyệt", "Tỷ lệ đề xuất được duyệt %"};
            for (int i = 0; i < sheads.length; i++) sh.createCell(i).setCellValue(sheads[i]);
            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------- 2. upload
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", required = false) String kpiCode,
            @RequestParam(value = "separate", defaultValue = "false") boolean separate,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "duplicate_strategy", required = false, defaultValue = "SKIP_DUPLICATES") String duplicateStrategy,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {

        JSONObject result = new JSONObject();
        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String activeKpi = normalizeKpiCode(kpiCode);
        boolean isSeparate = separate && activeKpi != null;
        String defaultFilename = isSeparate ? separateTemplateFilename(activeKpi) : TEMPLATE_FILENAME;
        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : defaultFilename;
        String batchId = UUID.randomUUID().toString();
        PeriodInfo defaultPeriod = normalizePeriod(period, null);

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Không thể đọc dữ liệu tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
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
                parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, fromSheet, periodMeta,
                        isSeparate, activeKpi, errors);
            } else if (isSeparate && detailSheet == null) {
                errors.add("Không tìm thấy sheet dữ liệu hợp lệ cho KPI " + activeKpi + ". Vui lòng sử dụng đúng file mẫu " + activeKpi + ".");
            }
            if (!errors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", errors.subList(0, Math.min(3, errors.size()))));
                return ResponseEntity.badRequest().body(result.toString());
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
                if (!finals.containsKey(e.getKey()) && (c.explicitRow || c.total > 0 || c.onTime > 0 || c.approved > 0)) {
                    c.rowOrder = order++;
                    finals.put(e.getKey(), c);
                }
            }

            if (finals.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", isSeparate
                        ? ("Không tìm thấy dòng dữ liệu hợp lệ trong tệp Excel " + activeKpi + ". Vui lòng nhập số liệu ở dòng kỳ báo cáo.")
                        : "Không tìm thấy dòng dữ liệu hợp lệ trong tệp Excel. Vui lòng điền ít nhất 1 hồ sơ CAPA ở sheet \"Danh sach CAPA\" hoặc số liệu > 0 ở sheet \"Tong hop\".");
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

            if (batchLedgerService != null && !isSeparate && finals.size() == 1) {
                Map.Entry<String, SummaryRow> singleEntry = finals.entrySet().iterator().next();
                String pCode = singleEntry.getKey();
                return handleMultiBatchUploadC5Capa(
                    pCode, singleEntry.getValue(), detailsByPeriod.get(pCode), fileBytes, originalFilename,
                    uploadedBy, uploadedByName, KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                    targetBatchId, batchLabel, sourceOrgId, sourceOrgName, duplicateStrategy, dryRun, confirmWarnings
                );
            }

            int detailCount = 0;
            for (Map.Entry<String, SummaryRow> entry : finals.entrySet()) {
                String pCode = entry.getKey();
                SummaryRow s = entry.getValue();

                if (isSeparate) {
                    upsertSummarySeparate(s, uploadedBy, activeKpi);
                } else {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pCode);
                    insertSummary(s, uploadedBy);
                }

                List<DetailRow> list = detailsByPeriod.get(pCode);
                if (list != null && !list.isEmpty()) {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pCode);
                    insertDetails(list);
                    detailCount += list.size();
                }

                if (isSeparate) {
                    String srcNote = buildSeparateNote(activeKpi, "Từ tệp \"" + originalFilename + "\"", s);
                    syncSeparate(s, activeKpi, srcNote, "EXCEL_UPLOAD");
                } else {
                    String srcNote = String.format(
                        "[Từ tệp \"%s\"]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                        originalFilename, s.label, s.total, s.onTime, s.total, s.onTimeRate, s.approved, s.total, s.approvalRate);
                    syncAll(s, srcNote, "EXCEL_UPLOAD");
                }
            }

            String target = defaultPeriod.periodCode;
            if (!finals.containsKey(target)) target = finals.keySet().iterator().next();

            JSONObject res = buildDataResponse(target, isSeparate ? activeKpi : null);
            res.put("status", "SUCCESS");
            res.put("message", isSeparate
                    ? String.format("Đã tải lên và đồng bộ dữ liệu %s thành công.", activeKpi)
                    : String.format("Đã tải lên thành công %d kỳ báo cáo (%d hồ sơ CAPA chi tiết).", finals.size(), detailCount));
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

    private void upsertSummarySeparate(SummaryRow s, Integer uploadedBy, String activeKpi) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_c5_capa_summary WHERE period_code = ?",
            s.periodCode);
        if (existing.isEmpty()) {
            insertSummary(s, uploadedBy);
            return;
        }
        long id = ((Number) existing.get(0).get("id")).longValue();
        if ("C5.01".equals(activeKpi)) {
            jdbcTemplate.update(
                "UPDATE dbo.kpi_c5_capa_summary SET report_period_label = ?, total_capa_opened = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, uploaded_by = ?, " +
                "updated_at = SYSDATETIME(), batch_id = ? WHERE id = ?",
                s.label, s.total, s.sourceMode, s.notes, s.fileName, uploadedBy, s.batchId, id);
        } else if ("C5.02".equals(activeKpi)) {
            jdbcTemplate.update(
                "UPDATE dbo.kpi_c5_capa_summary SET report_period_label = ?, total_capa_opened = ?, " +
                "completed_on_time_count = ?, completed_late_count = ?, open_count = ?, on_time_rate = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, uploaded_by = ?, " +
                "updated_at = SYSDATETIME(), batch_id = ? WHERE id = ?",
                s.label, s.total, s.onTime, s.late, s.open, s.onTimeRate,
                s.sourceMode, s.notes, s.fileName, uploadedBy, s.batchId, id);
        } else if ("C5.03".equals(activeKpi)) {
            jdbcTemplate.update(
                "UPDATE dbo.kpi_c5_capa_summary SET report_period_label = ?, total_capa_opened = ?, " +
                "approved_count = ?, approval_rate = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, uploaded_by = ?, " +
                "updated_at = SYSDATETIME(), batch_id = ? WHERE id = ?",
                s.label, s.total, s.approved, s.approvalRate,
                s.sourceMode, s.notes, s.fileName, uploadedBy, s.batchId, id);
        } else {
            jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", s.periodCode);
            insertSummary(s, uploadedBy);
        }
    }

    private String buildSeparateNote(String activeKpi, String prefix, SummaryRow s) {
        if ("C5.01".equals(activeKpi)) {
            return String.format("[%s]: Kỳ %s có %d hồ sơ CAPA mở (C5.01).", prefix, s.label, s.total);
        }
        if ("C5.02".equals(activeKpi)) {
            return String.format("[%s]: Kỳ %s có %d/%d hồ sơ CAPA khép vòng đúng hạn (%.2f%%) (C5.02).",
                    prefix, s.label, s.onTime, s.total, s.onTimeRate);
        }
        if ("C5.03".equals(activeKpi)) {
            return String.format("[%s]: Kỳ %s có %d/%d đề xuất cải tiến được phê duyệt (%.2f%%) (C5.03).",
                    prefix, s.label, s.approved, s.total, s.approvalRate);
        }
        return String.format(
            "[%s]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
            prefix, s.label, s.total, s.onTime, s.total, s.onTimeRate, s.approved, s.total, s.approvalRate);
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
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject p = new JSONObject(body);
            PeriodInfo pi = normalizePeriod(p.optString("period", null), null);
            String activeKpi = normalizeKpiCode(p.optString("kpi_code", null));
            boolean isSeparate = p.optBoolean("separate", false) && activeKpi != null;

            Integer total = optInt(p, "total_capa_opened");
            Integer onTime = optInt(p, "completed_on_time_count");
            Integer late = optInt(p, "completed_late_count");
            Integer approved = optInt(p, "approved_count");

            if (isSeparate) {
                if ("C5.01".equals(activeKpi)) {
                    onTime = null;
                    late = null;
                    approved = null;
                    if (total == null || total < 0) {
                        return bad(result, "Tổng số CAPA mở trong kỳ phải là số nguyên ≥ 0.");
                    }
                } else if ("C5.02".equals(activeKpi)) {
                    approved = null;
                    if (total == null || total <= 0) {
                        return bad(result, "Tổng số CAPA mở trong kỳ phải là số nguyên > 0.");
                    }
                    if (onTime == null || onTime < 0 || (late != null && late < 0)) {
                        return bad(result, "Số lượng CAPA hoàn thành phải là số nguyên ≥ 0.");
                    }
                } else if ("C5.03".equals(activeKpi)) {
                    onTime = null;
                    late = null;
                    if (total == null || total <= 0) {
                        return bad(result, "Tổng số đề xuất / CAPA phải là số nguyên > 0.");
                    }
                    if (approved == null || approved < 0) {
                        return bad(result, "Số đề xuất được duyệt (C5.03) phải là số nguyên ≥ 0.");
                    }
                }
            } else {
                if (total == null) {
                    return bad(result, "Vui lòng nhập Tổng số CAPA mở trong kỳ.");
                }
                if (total < 0 || (onTime != null && onTime < 0) || (late != null && late < 0) || (approved != null && approved < 0)) {
                    return bad(result, "Số lượng CAPA không được nhỏ hơn 0.");
                }
            }
            int ot = onTime != null ? onTime : 0;
            int lt = late != null ? late : 0;
            int ap = approved != null ? approved : 0;
            if ((!isSeparate || "C5.02".equals(activeKpi)) && ot + lt > total) {
                return bad(result, "Tổng CAPA hoàn thành (đúng hạn + trễ hạn) không được lớn hơn tổng số CAPA mở.");
            }
            if ((!isSeparate || "C5.03".equals(activeKpi)) && ap > total) {
                return bad(result, "Số đề xuất / CAPA được duyệt không được lớn hơn tổng số đề xuất / CAPA.");
            }

            SummaryRow s = new SummaryRow();
            s.rowOrder = 1;
            s.periodCode = pi.periodCode;
            s.label = pi.label;
            s.total = total;
            s.onTime = ot;
            s.late = lt;
            s.open = Math.max(0, total - ot - lt);
            s.approved = ap;
            finalizeRates(s);
            s.sourceMode = "MANUAL_DIRECT";
            String notes = p.optString("notes", "").trim();
            if (!notes.isEmpty()) {
                s.notes = notes;
            } else if (isSeparate) {
                s.notes = buildSeparateNote(activeKpi, "Nhập trực tiếp", s);
            } else {
                s.notes = String.format("Nhập trực tiếp: %d CAPA mở; %d đúng hạn; %d được duyệt.", total, ot, ap);
            }
            s.fileName = "Nhập trực tiếp";
            s.batchId = UUID.randomUUID().toString();
            Integer uploadedBy = optInt(p, "uploaded_by");

            if (isSeparate) {
                upsertSummarySeparate(s, uploadedBy, activeKpi);
                String srcNote = buildSeparateNote(activeKpi, "Nhập trực tiếp", s);
                syncSeparate(s, activeKpi, srcNote, "MANUAL");
            } else {
                jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
                if (p.optBoolean("clear_details", false)) {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pi.periodCode);
                }
                insertSummary(s, uploadedBy);

                String srcNote = String.format(
                    "[Nhập trực tiếp]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                    pi.label, total, ot, total, s.onTimeRate, ap, total, s.approvalRate);
                syncAll(s, srcNote, "MANUAL");
            }

            JSONObject res = buildDataResponse(pi.periodCode, isSeparate ? activeKpi : null);
            res.put("status", "SUCCESS");
            res.put("message", isSeparate
                    ? String.format("Đã lưu số liệu KPI %s thành công.", activeKpi)
                    : "Đã lưu số liệu KPI C5.01 – C5.03 thành công.");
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
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", required = false) String kpiCode,
            @RequestParam(value = "separate", defaultValue = "false") boolean separate) {
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            String activeKpi = separate ? normalizeKpiCode(kpiCode) : null;
            JSONObject res = buildDataResponse(pi.periodCode, activeKpi);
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
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(
            @RequestParam("period") String period,
            @RequestParam(value = "kpi_code", required = false) String kpiCode,
            @RequestParam(value = "separate", defaultValue = "false") boolean separate,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            String activeKpi = separate ? normalizeKpiCode(kpiCode) : null;
            if (batchLedgerService != null && !separate) {
                if (isAnyCapaPeriodApproved(pi.periodCode)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.01", pi.periodCode);
                }
                ensureLegacySeededC5Capa(pi.periodCode);
                batchLedgerService.deleteAllBatches(
                    "C5.01", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.COUNT, actorId, actorName,
                    "Xóa toàn bộ các đợt dữ liệu CAPA (C5.01-C5.03) trong kỳ"
                );
                jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
                JSONObject payload = buildDataResponse(pi.periodCode, null);
                payload.put("status", "SUCCESS");
                payload.put("period_code", pi.periodCode);
                payload.put("message", "Đã xóa toàn bộ các đợt dữ liệu CAPA (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok(payload.toString());
            }
            int d = 0, s = 0;
            if ("C5.02".equals(activeKpi) || "C5.03".equals(activeKpi)) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 id, total_capa_opened, completed_on_time_count, completed_late_count, approved_count " +
                    "FROM dbo.kpi_c5_capa_summary WHERE period_code = ?",
                    pi.periodCode);
                if (!rows.isEmpty()) {
                    Map<String, Object> row = rows.get(0);
                    long id = ((Number) row.get("id")).longValue();
                    int total = num(row.get("total_capa_opened"));
                    int onTime = num(row.get("completed_on_time_count"));
                    int late = num(row.get("completed_late_count"));
                    int approved = num(row.get("approved_count"));
                    if ("C5.02".equals(activeKpi) && approved > 0) {
                        s = jdbcTemplate.update(
                            "UPDATE dbo.kpi_c5_capa_summary SET completed_on_time_count = 0, completed_late_count = 0, " +
                            "open_count = ?, on_time_rate = 0, updated_at = SYSDATETIME() WHERE id = ?",
                            total, id);
                    } else if ("C5.03".equals(activeKpi) && (onTime > 0 || late > 0)) {
                        s = jdbcTemplate.update(
                            "UPDATE dbo.kpi_c5_capa_summary SET approved_count = 0, approval_rate = 0, " +
                            "updated_at = SYSDATETIME() WHERE id = ?",
                            id);
                    } else {
                        d = jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pi.periodCode);
                        s = jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
                    }
                }
            } else {
                d = jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_details WHERE period_code = ?", pi.periodCode);
                s = jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
            }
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

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchC5Capa(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(period, null);
        if (isAnyCapaPeriodApproved(pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.01", pi.periodCode);
        }
        ensureLegacySeededC5Capa(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
            "C5.01", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.COUNT, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesC5Capa(pi, outcome.activeBatches, actorId);
        JSONObject payload = buildDataResponse(pi.periodCode, null);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId)
            .put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng." : "Đã xóa đợt dữ liệu và tính lại chỉ tiêu C5.01–C5.03.");
        return ResponseEntity.ok(payload.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchC5Capa(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata(
            "C5.01", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
            body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
            body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null
        );
        if (!ok) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        JSONObject payload = buildDataResponse(pi.periodCode, null);
        payload.put("status", "SUCCESS");
        return ResponseEntity.ok(payload.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchC5Capa(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (isAnyCapaPeriodApproved(pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.01", pi.periodCode);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
            "C5.01", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.COUNT, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesC5Capa(pi, outcome.activeBatches, actorId);
        JSONObject payload = buildDataResponse(pi.periodCode, null);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId)
            .put("message", "Đã khôi phục thành công dữ liệu CAPA (C5.01–C5.03) từ lịch sử.");
        return ResponseEntity.ok(payload.toString());
    }

    private boolean isAnyCapaPeriodApproved(String periodCode) {
        if (batchLedgerService == null) return false;
        return batchLedgerService.isPeriodApproved("C5.01", periodCode)
            || batchLedgerService.isPeriodApproved("C5.02", periodCode)
            || batchLedgerService.isPeriodApproved("C5.03", periodCode);
    }

    private String capaNaturalKey(String capaCode, String ownerUnit, String title) {
        if (capaCode != null && !capaCode.trim().isEmpty()) {
            return "C|" + capaCode.trim().toUpperCase(Locale.ROOT);
        }
        String u = normalizeText(ownerUnit);
        String t = normalizeText(title);
        return (u.isEmpty() && t.isEmpty()) ? "" : ("T|" + u + "|" + t);
    }

    private Map<String, Set<String>> loadExistingCapaKeysByBatch(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, capa_code, owner_unit, capa_title FROM dbo.kpi_c5_capa_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = capaNaturalKey(
                    Objects.toString(r.get("capa_code"), ""),
                    Objects.toString(r.get("owner_unit"), ""),
                    Objects.toString(r.get("capa_title"), "")
                );
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) {
            log.debug("loadExistingCapaKeysByBatch notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededC5Capa(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, total_capa_opened, completed_on_time_count, " +
                "completed_late_count, open_count, approved_count, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_c5_capa_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = num(r.get("total_capa_opened"));
            int onTime = num(r.get("completed_on_time_count"));
            int late = num(r.get("completed_late_count"));
            int open = num(r.get("open_count"));
            int approved = num(r.get("approved_count"));
            batchLedgerService.ensureLegacyRosterSeeded(
                "C5.01", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""),
                KpiShortFormController.ShortShape.COUNT, (double) total, null, (double) total, Math.max(total, 1),
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null),
                r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
            JSONObject mj = new JSONObject()
                .put("total", total).put("on_time", onTime).put("late", late)
                .put("open", open).put("approved", approved);
            jdbcTemplate.update(
                "UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'C5.01' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                mj.toString(), periodCode);
        } catch (Exception e) {
            log.debug("ensureLegacySeededC5Capa notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchUploadC5Capa(
            String pCode, SummaryRow s, List<DetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy,
            boolean dryRun, boolean confirmWarnings) {
        PeriodInfo pi = new PeriodInfo(pCode, s.label);
        if (!dryRun && isAnyCapaPeriodApproved(pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.01", pCode);
        }
        ensureLegacySeededC5Capa(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
            "C5.01", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<DetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (DetailRow d : effectiveDetails) {
                String k = capaNaturalKey(d.capaCode, d.ownerUnit, d.title);
                if (!k.isEmpty()) incomingKeys.put(k, d.title);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingCapaKeysByBatch(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = s.total, effOnTime = s.onTime, effLate = s.late, effOpen = s.open, effApproved = s.approved;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<DetailRow> filtered = new ArrayList<>();
            int ot = 0, lt = 0, op = 0, ap = 0;
            for (DetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(capaNaturalKey(d.capaCode, d.ownerUnit, d.title))) {
                    filtered.add(d);
                    if ("ON_TIME".equals(d.completionStatus)) ot++;
                    else if ("LATE".equals(d.completionStatus)) lt++;
                    else op++;
                    if (d.approved) ap++;
                }
            }
            effectiveDetails = filtered;
            effTotal = filtered.size();
            effOnTime = ot;
            effLate = lt;
            effOpen = op;
            effApproved = ap;
        }

        JSONObject metrics = new JSONObject()
            .put("total", effTotal).put("on_time", effOnTime).put("late", effLate)
            .put("open", effOpen).put("approved", effApproved);

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "C5.01";
        incoming.periodCode = pCode;
        incoming.reportPeriodLabel = s.label;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.COUNT;
        incoming.numerator = (double) effTotal;
        incoming.denominator = null;
        incoming.computedValue = (double) effTotal;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1);
        incoming.metricsJson = metrics.toString();
        incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel;
        incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.notes = s.notes;
        incoming.uploadedBy = uploadedBy;
        incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "hồ sơ CAPA");
        }
        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse("C5.01", pCode, s.label, "hồ sơ CAPA", isAnyCapaPeriodApproved(pCode), preview);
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
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            for (DetailRow d : effectiveDetails) d.batchId = committedBatchId;
            insertDetails(effectiveDetails);
        }

        recomputeSummaryFromActiveBatchesC5Capa(pi, committed.activeBatches, uploadedBy);
        JSONObject payload = buildDataResponse(pCode, null);
        payload.put("status", "SUCCESS")
            .put("operation_id", committed.operationId)
            .put("upload_mode", committed.uploadMode.name())
            .put("active_batch_count", committed.activeBatches.size())
            .put("parsed_period_count", 1)
            .put("parsed_detail_count", effectiveDetails.size())
            .put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho CAPA C5.01–C5.03 (tổng hợp %d đợt).", committed.createdBatch.batchNo, committed.activeBatches.size())
                : String.format("Đã tải lên thành công %d hồ sơ CAPA cho C5.01–C5.03.", effectiveDetails.size()));
        return ResponseEntity.ok(payload.toString());
    }

    private void recomputeSummaryFromActiveBatchesC5Capa(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_c5_capa_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty()) return;

        int total = 0, onTime = 0, late = 0, open = 0, approved = 0;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try {
                    JSONObject mj = new JSONObject(b.metricsJson);
                    total += mj.optInt("total", b.numerator != null ? (int) Math.round(b.numerator) : 0);
                    onTime += mj.optInt("on_time", 0);
                    late += mj.optInt("late", 0);
                    open += mj.optInt("open", 0);
                    approved += mj.optInt("approved", 0);
                    continue;
                } catch (Exception ignore) {}
            }
            if (b.numerator != null) total += (int) Math.round(b.numerator);
        }

        SummaryRow s = new SummaryRow();
        s.rowOrder = 1;
        s.periodCode = pi.periodCode;
        s.label = pi.label;
        s.total = total;
        s.onTime = onTime;
        s.late = late;
        s.open = Math.max(0, total - onTime - late);
        s.approved = approved;
        finalizeRates(s);
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        s.sourceMode = latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD";
        s.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        s.batchId = latest.batchId;
        s.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %d CAPA mở; %d/%d đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                activeBatches.size(), s.total, s.onTime, s.total, s.onTimeRate, s.approved, s.total, s.approvalRate)
            : (latest.notes != null ? latest.notes : String.format("Tổng hợp từ %d hồ sơ CAPA.", s.total));
        insertSummary(s, actorId);
        syncAll(s, s.notes, "EXCEL_UPLOAD");
    }

    // ------------------------------------------------------------ sheet parsing
    private Sheet findDetailSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            String n = normalizeText(s.getSheetName());
            if (n.contains("huong dan") || n.contains("huongdan") || n.contains("tong hop")) continue;
            if (hasHeader(s, "ma capa", "han hoan thanh", "ngay hoan thanh")) return s;
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook wb, Sheet detail) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            if (s == detail) continue;
            String n = normalizeText(s.getSheetName());
            if (n.contains("huong dan") || n.contains("huongdan")) continue;
            if (n.contains("tong hop") || n.contains("summary")) return s;
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            if (s == detail) continue;
            String n = normalizeText(s.getSheetName());
            if (n.contains("huong dan") || n.contains("huongdan")) continue;
            if (hasHeader(s, "tong so capa", "tong so de xuat", "c5.01", "c5.02", "c5.03", "hoan thanh dung han", "duoc duyet")) {
                return s;
            }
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
                                   Map<String, SummaryRow> out, Map<String, PeriodInfo> meta,
                                   boolean isSeparate, String activeKpi, List<String> errors) {
        int headerRow = -1;
        int cPeriod = -1, cTotal = -1, cOnTime = -1, cLate = -1, cOpen = -1, cApproved = -1, cNote = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasPeriodOrStt = false;
            boolean hasMetricHeader = false;
            for (int c = 0; c < Math.min(14, Math.max(0, row.getLastCellNum())); c++) {
                String t = normalizeText(cellString(row.getCell(c), ev));
                if (t.isEmpty() || t.startsWith("bieu mau nhap lieu")) continue;
                if (t.equals("stt") || t.startsWith("nam") || t.startsWith("ky") || t.contains("chu ky")) {
                    hasPeriodOrStt = true;
                }
                if (t.contains("tong so capa") || t.contains("tong so de xuat")
                        || t.contains("hoan thanh dung han") || t.contains("duoc duyet")
                        || (t.contains("tong") && t.contains("c5.01"))) {
                    hasMetricHeader = true;
                }
            }
            if (hasPeriodOrStt && hasMetricHeader) {
                headerRow = r;
                for (int c = 0; c < Math.min(14, Math.max(0, row.getLastCellNum())); c++) {
                    String h = normalizeText(cellString(row.getCell(c), ev));
                    if (h.contains("ty le")) continue;
                    if (h.startsWith("nam") || h.startsWith("ky") || h.contains("chu ky")) cPeriod = c;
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

        if (headerRow < 0) {
            if (isSeparate) {
                errors.add("Không tìm thấy dòng tiêu đề hợp lệ cho KPI " + activeKpi + ". Vui lòng sử dụng đúng file mẫu " + activeKpi + ".");
                return;
            }
            headerRow = 3;
            cPeriod = 1; cTotal = 2; cOnTime = 3; cLate = 4; cOpen = 5; cApproved = 7;
        } else if (!isSeparate) {
            if (cPeriod < 0) cPeriod = 1;
            if (cTotal < 0) cTotal = 2;
        }

        if (isSeparate) {
            if (cPeriod < 0) cPeriod = 1;
            if ("C5.01".equals(activeKpi) && (cTotal < 0 || cOnTime >= 0 || cApproved >= 0)) {
                errors.add("Tệp Excel không khớp biểu mẫu riêng KPI C5.01. Vui lòng sử dụng đúng file mẫu C5.01.");
                return;
            }
            if ("C5.02".equals(activeKpi) && (cTotal < 0 || cOnTime < 0 || cApproved >= 0)) {
                errors.add("Tệp Excel không khớp biểu mẫu riêng KPI C5.02. Vui lòng sử dụng đúng file mẫu C5.02.");
                return;
            }
            if ("C5.03".equals(activeKpi) && (cTotal < 0 || cApproved < 0 || cOnTime >= 0)) {
                errors.add("Tệp Excel không khớp biểu mẫu riêng KPI C5.03. Vui lòng sử dụng đúng file mẫu C5.03.");
                return;
            }
        }

        for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            String firstCell = normalizeText(cellString(row.getCell(0), ev));
            if (firstCell.startsWith("ghi chu") || firstCell.startsWith("luu y")) break;

            String rawPeriod = cPeriod >= 0 ? cellString(row.getCell(cPeriod), ev) : "";
            if (rawPeriod.isEmpty() || normalizeText(rawPeriod).startsWith("ghi chu")) continue;

            Integer total = cTotal >= 0 ? parseNonNegativeInt(row.getCell(cTotal), ev) : null;
            Integer onTime = cOnTime >= 0 ? parseNonNegativeInt(row.getCell(cOnTime), ev) : null;
            Integer late = cLate >= 0 ? parseNonNegativeInt(row.getCell(cLate), ev) : null;
            Integer open = cOpen >= 0 ? parseNonNegativeInt(row.getCell(cOpen), ev) : null;
            Integer approved = cApproved >= 0 ? parseNonNegativeInt(row.getCell(cApproved), ev) : null;

            if (isSeparate) {
                if (total == null && onTime == null && late == null && approved == null) continue;
                if ("C5.02".equals(activeKpi) && !isValidStrictSchoolYear(rawPeriod)) {
                    errors.add("Dòng " + (r + 1) + ": Năm học \"" + rawPeriod + "\" không hợp lệ. Vui lòng nhập đúng định dạng yyyy-yyyy (ví dụ: 2025-2026).");
                    continue;
                }
                if ("C5.01".equals(activeKpi)) {
                    if (total == null || total < 0) {
                        errors.add("Dòng " + (r + 1) + ": Tổng số CAPA mở phải là số nguyên ≥ 0.");
                        continue;
                    }
                    onTime = 0; late = 0; open = 0; approved = 0;
                } else if ("C5.02".equals(activeKpi)) {
                    if (total == null || total <= 0) {
                        errors.add("Dòng " + (r + 1) + ": Tổng số CAPA mở phải là số nguyên > 0.");
                        continue;
                    }
                    if (onTime == null || onTime < 0) {
                        errors.add("Dòng " + (r + 1) + ": Vui lòng nhập số CAPA hoàn thành đúng hạn ≥ 0.");
                        continue;
                    }
                    int ltVal = late != null ? late : 0;
                    if (onTime + ltVal > total) {
                        errors.add("Dòng " + (r + 1) + ": Tổng CAPA hoàn thành (đúng hạn + trễ hạn) không được lớn hơn tổng số CAPA mở.");
                        continue;
                    }
                    approved = 0;
                } else if ("C5.03".equals(activeKpi)) {
                    if (total == null || total <= 0) {
                        errors.add("Dòng " + (r + 1) + ": Tổng số đề xuất / CAPA phải là số nguyên > 0.");
                        continue;
                    }
                    if (approved == null || approved < 0) {
                        errors.add("Dòng " + (r + 1) + ": Vui lòng nhập số đề xuất được duyệt ≥ 0.");
                        continue;
                    }
                    if (approved > total) {
                        errors.add("Dòng " + (r + 1) + ": Số đề xuất được duyệt không được lớn hơn tổng số đề xuất / CAPA.");
                        continue;
                    }
                    onTime = 0; late = 0; open = 0;
                }
            }

            int ot = onTime != null ? onTime : 0;
            int lt = late != null ? late : 0;
            int op = open != null ? open : 0;
            int ap = approved != null ? approved : 0;
            int tot = isSeparate
                    ? (total != null ? total : 0)
                    : (total != null ? Math.max(total, ot + lt + op) : (ot + lt + op));
            if (open == null) op = Math.max(0, tot - ot - lt);
            if (!isSeparate && ap > tot) ap = tot;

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
            s.explicitRow = isSeparate;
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
        return buildDataResponse(targetPeriod, null);
    }

    private JSONObject buildDataResponse(String targetPeriod, String separateKpi) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", separateKpi != null ? separateKpi : "C5.01-C5.03");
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
        String ledgerPeriod = selected != null ? selected.getString("period_code") : target.periodCode;
        List<String> activeBatchIds = Collections.emptyList();
        if (batchLedgerService != null && separateKpi == null && ledgerPeriod != null && !ledgerPeriod.isEmpty()) {
            ensureLegacySeededC5Capa(ledgerPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(
                res, "C5.01", ledgerPeriod,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG
            );
            activeBatchIds = KpiBatchLedgerService.extractActiveBatchIds(
                batchLedgerService.listBatches("C5.01", ledgerPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false)
            );
        }

        JSONArray details = new JSONArray();
        if (selected != null) {
            res.put("active_row", selected);
            res.put("active_report_label", selected.getString("report_period_label"));
            res.put("active_value_c501", selected.getInt("total_capa_opened"));
            res.put("active_value_c502", selected.getDouble("on_time_rate"));
            res.put("active_value_c503", selected.getDouble("approval_rate"));
            if ("C5.02".equals(separateKpi)) {
                res.put("active_value", selected.getDouble("on_time_rate"));
            } else if ("C5.03".equals(separateKpi)) {
                res.put("active_value", selected.getDouble("approval_rate"));
            } else {
                res.put("active_value", selected.getInt("total_capa_opened"));
            }

            String srcMode = selected.optString("source_mode", "EXCEL_UPLOAD");
            String prefix = "MANUAL_DIRECT".equalsIgnoreCase(srcMode)
                    ? "Nhập trực tiếp"
                    : ("Từ tệp \"" + selected.optString("file_name", "Excel") + "\"");
            if ("C5.01".equals(separateKpi)) {
                res.put("calc_note", String.format(
                    "[%s]: Kỳ %s có %d hồ sơ CAPA mở (C5.01).",
                    prefix, selected.getString("report_period_label"),
                    selected.getInt("total_capa_opened")));
            } else if ("C5.02".equals(separateKpi)) {
                res.put("calc_note", String.format(
                    "[%s]: Kỳ %s có %d/%d hồ sơ CAPA khép vòng đúng hạn (%.2f%%) (C5.02).",
                    prefix, selected.getString("report_period_label"),
                    selected.getInt("completed_on_time_count"), selected.getInt("total_capa_opened"),
                    selected.getDouble("on_time_rate")));
            } else if ("C5.03".equals(separateKpi)) {
                res.put("calc_note", String.format(
                    "[%s]: Kỳ %s có %d/%d đề xuất cải tiến được phê duyệt (%.2f%%) (C5.03).",
                    prefix, selected.getString("report_period_label"),
                    selected.getInt("approved_count"), selected.getInt("total_capa_opened"),
                    selected.getDouble("approval_rate")));
            } else {
                res.put("calc_note", String.format(
                    "[%s]: Kỳ %s có %d CAPA mở; %d/%d khép vòng đúng hạn (%.2f%%); %d/%d được duyệt (%.2f%%).",
                    prefix, selected.getString("report_period_label"),
                    selected.getInt("total_capa_opened"),
                    selected.getInt("completed_on_time_count"), selected.getInt("total_capa_opened"), selected.getDouble("on_time_rate"),
                    selected.getInt("approved_count"), selected.getInt("total_capa_opened"), selected.getDouble("approval_rate")));
            }

            List<Map<String, Object>> detailRows;
            if (batchLedgerService != null && separateKpi == null && !activeBatchIds.isEmpty()) {
                Object[] args = new Object[activeBatchIds.size() + 1];
                args[0] = selected.getString("period_code");
                for (int i = 0; i < activeBatchIds.size(); i++) args[i + 1] = activeBatchIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1000 id, period_code, report_period_label, row_order, capa_code, capa_title, owner_unit, " +
                    "opened_date, due_date, completed_date, approval_status, is_approved, completion_status, is_on_time, days_diff, notes " +
                    "FROM dbo.kpi_c5_capa_details WHERE period_code = ? AND batch_id IN (" +
                    KpiBatchLedgerService.buildInPlaceholders(activeBatchIds.size()) + ") ORDER BY row_order ASC, id ASC",
                    args);
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1000 id, period_code, report_period_label, row_order, capa_code, capa_title, owner_unit, " +
                    "opened_date, due_date, completed_date, approval_status, is_approved, completion_status, is_on_time, days_diff, notes " +
                    "FROM dbo.kpi_c5_capa_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
                    selected.getString("period_code"));
            }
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

    private void syncSeparate(SummaryRow s, String activeKpi, String notes, String entrySource) {
        if ("C5.01".equals(activeKpi)) {
            syncToKpiDataPoints("C5.01", s.periodCode, s.label, s.total, notes, entrySource);
        } else if ("C5.02".equals(activeKpi)) {
            syncToKpiDataPoints("C5.02", s.periodCode, s.label, s.onTimeRate, notes, entrySource);
        } else if ("C5.03".equals(activeKpi)) {
            syncToKpiDataPoints("C5.03", s.periodCode, s.label, s.approvalRate, notes, entrySource);
        }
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
    private static final Pattern STRICT_SCHOOL_YEAR_PATTERN = Pattern.compile("^(\\d{4})-(\\d{4})$");

    private static boolean isValidStrictSchoolYear(String raw) {
        if (raw == null) return false;
        Matcher m = STRICT_SCHOOL_YEAR_PATTERN.matcher(raw.trim());
        if (!m.matches()) return false;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        return y1 >= 2000 && y1 <= 2099 && y2 == y1 + 1;
    }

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
