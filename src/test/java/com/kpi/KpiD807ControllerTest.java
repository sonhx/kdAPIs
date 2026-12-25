package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiD807ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private KpiD807CalculationService kpiD807CalculationService;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiD807Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void shortFormTemplateHasTwoSheetsAndThreePureInputColumns() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/d807/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet summarySheet = wb.getSheetAt(0);
            assertEquals("Biểu mẫu nhập liệu KPI D8.07 — TỶ LỆ HỒ SƠ QA ĐƯỢC SỐ HÓA",
                    summarySheet.getRow(1).getCell(0).getStringCellValue());
            Row header = summarySheet.getRow(3);
            assertNotNull(header);
            assertEquals("Năm học", header.getCell(0).getStringCellValue());
            assertEquals("Tổng hồ sơ QA", header.getCell(1).getStringCellValue());
            assertEquals("Hồ sơ đã số hóa", header.getCell(2).getStringCellValue());
            assertTrue(header.getCell(3) == null || header.getCell(3).getStringCellValue().isEmpty());
            assertEquals("2026-2027", summarySheet.getRow(4).getCell(0).getStringCellValue());
            assertTrue(summarySheet.getRow(5) == null || summarySheet.getRow(5).getCell(0) == null || summarySheet.getRow(5).getCell(0).getStringCellValue().isEmpty());
            assertTrue(summarySheet.getRow(6) == null || summarySheet.getRow(6).getCell(0) == null || summarySheet.getRow(6).getCell(0).getStringCellValue().isEmpty());
            for (int r = 0; r <= summarySheet.getLastRowNum(); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }

            Sheet guideSheet = wb.getSheetAt(1);
            StringBuilder guideText = new StringBuilder();
            for (int r = 0; r <= guideSheet.getLastRowNum(); r++) {
                Row row = guideSheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    if (cell != null && cell.getCellType() == CellType.STRING) {
                        guideText.append(cell.getStringCellValue()).append('\n');
                    }
                }
            }
            assertTrue(guideText.toString().contains("Năm học"));
            assertFalse(guideText.toString().contains("Danh sach ho so QA"));
        }
    }

    @Test
    void uploadShortFormSummaryWithSchoolYearSucceeds() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d807/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheet("Tong hop");
            Row r = ws.getRow(4);
            r.getCell(0).setCellValue("2025-2026");
            Cell totalCell = r.getCell(1);
            if (totalCell == null) totalCell = r.createCell(1);
            totalCell.setCellValue(200);
            Cell digCell = r.getCell(2);
            if (digCell == null) digCell = r.createCell(2);
            digCell.setCellValue(170);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 4L);
        summaryRow.put("period_code", "SCHOOLYEAR_2025-2026");
        summaryRow.put("report_period_label", "2025-2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_qa_records", 200);
        summaryRow.put("digitized_records", 170);
        summaryRow.put("in_progress_records", 0);
        summaryRow.put("not_digitized_records", 30);
        summaryRow.put("digitization_rate", 85.00);
        summaryRow.put("source_mode", "EXCEL_UPLOAD");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("file_name", "d807_2025_2026.xlsx");
        summaryRow.put("batch_id", "D807_SY_1");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_summary ORDER BY")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
                "file", "d807_2025_2026.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d807/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_value").value(85.0));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_d807_digitized_records_summary"), any(Object[].class));
    }

    @Test
    void templateHasThreeStandardSheetsHeadersAndStatusDropdown() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/d807/template?long_form=true"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Danh sach ho so QA", wb.getSheetName(0));
            assertEquals("Tong hop", wb.getSheetName(1));
            assertEquals("Huongdan", wb.getSheetName(2));

            Sheet detailSheet = wb.getSheetAt(0);
            Row detailHeader = detailSheet.getRow(3);
            assertNotNull(detailHeader);
            assertTrue(detailHeader.getCell(1).getStringCellValue().contains("Kỳ báo cáo"));
            assertTrue(detailHeader.getCell(3).getStringCellValue().contains("Tên hồ sơ QA"));
            assertTrue(detailHeader.getCell(6).getStringCellValue().contains("Trạng thái số hóa"));
            assertFalse(detailSheet.getDataValidations().isEmpty());

            Sheet summarySheet = wb.getSheetAt(1);
            Row summaryHeader = summarySheet.getRow(3);
            assertNotNull(summaryHeader);
            assertTrue(summaryHeader.getCell(2).getStringCellValue().contains("Tổng hồ sơ QA"));
            assertTrue(summaryHeader.getCell(3).getStringCellValue().contains("Hồ sơ đã số hóa"));
            assertTrue(summaryHeader.getCell(6).getStringCellValue().contains("D8.07"));
        }
    }

    @Test
    void uploadDetailSheetAggregatesPersistsAndSyncs() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d807/template?long_form=true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet detail = wb.getSheet("Danh sach ho so QA");
            Object[][] rows = {
                {"2026", "HS-QA-01", "Hồ sơ tự đánh giá CSGD", "Kiểm định", "TT KT&ĐBCLGD", "Đã số hóa", "PDF", "https://ims.ptit.edu.vn/hs1"},
                {"2026", "HS-QA-02", "Báo cáo khảo sát SV cuối kỳ", "Khảo sát", "TT KT&ĐBCLGD", "Đã số hóa", "Link IMS QA", "https://ims.ptit.edu.vn/hs2"},
                {"2026", "HS-QA-03", "Hồ sơ CAPA học kỳ 1", "CAPA", "TT KT&ĐBCLGD", "Đã số hóa", "PDF", ""},
                {"2026", "HS-QA-04", "Biên bản họp Hội đồng QA", "IQA", "TT KT&ĐBCLGD", "Đang số hóa", "Scan", ""},
                {"2026", "HS-QA-05", "Hồ sơ lưu trữ đánh giá nội bộ", "IQA", "TT KT&ĐBCLGD", "Chưa số hóa", "Bản giấy", ""}
            };
            for (int i = 0; i < rows.length; i++) {
                Row r = detail.getRow(4 + i);
                for (int c = 0; c < rows[i].length; c++) {
                    Cell cell = r.getCell(c + 1);
                    if (cell == null) cell = r.createCell(c + 1);
                    cell.setCellValue((String) rows[i][c]);
                }
            }
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 1L);
        summaryRow.put("period_code", "ANNUAL_2026");
        summaryRow.put("report_period_label", "2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_qa_records", 5);
        summaryRow.put("digitized_records", 3);
        summaryRow.put("in_progress_records", 1);
        summaryRow.put("not_digitized_records", 1);
        summaryRow.put("digitization_rate", 60.00);
        summaryRow.put("source_mode", "EXCEL_UPLOAD");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("file_name", "d807_2026.xlsx");
        summaryRow.put("batch_id", "D807_1");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_summary ORDER BY")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ?"), eq("ANNUAL_2026")))
                .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
                "file", "d807_2026.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d807/upload")
                        .file(file)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("D8.07"))
                .andExpect(jsonPath("$.uploaded_details").value(5))
                .andExpect(jsonPath("$.active_value").value(60.0))
                .andExpect(jsonPath("$.active_row.digitized_records").value(3))
                .andExpect(jsonPath("$.active_row.total_qa_records").value(5));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_d807_digitized_records_summary"), any(Object[].class));
        verify(jdbcTemplate, atLeastOnce()).batchUpdate(contains("INSERT INTO dbo.kpi_d807_digitized_records_details"), any(BatchPreparedStatementSetter.class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadSummarySheetWhenDetailIsEmptySucceeds() throws Exception {
        byte[] summaryOnlyBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Tong hop");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Kỳ báo cáo (*)");
            hdr.createCell(2).setCellValue("Tổng hồ sơ QA (*)");
            hdr.createCell(3).setCellValue("Hồ sơ đã số hóa (*)");
            hdr.createCell(4).setCellValue("Đang số hóa");
            Row r = ws.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue("2026-12");
            r.createCell(2).setCellValue(200);
            r.createCell(3).setCellValue(170);
            r.createCell(4).setCellValue(10);
            wb.write(out);
            summaryOnlyBytes = out.toByteArray();
        }

        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 2L);
        summaryRow.put("period_code", "2026-12");
        summaryRow.put("report_period_label", "12/2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_qa_records", 200);
        summaryRow.put("digitized_records", 170);
        summaryRow.put("in_progress_records", 10);
        summaryRow.put("not_digitized_records", 20);
        summaryRow.put("digitization_rate", 85.00);
        summaryRow.put("source_mode", "EXCEL_UPLOAD");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("file_name", "d807_dec2026.xlsx");
        summaryRow.put("batch_id", "D807_2");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_summary ORDER BY")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ?"), eq("2026-12")))
                .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
                "file", "d807_dec2026.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                summaryOnlyBytes
        );

        mockMvc.perform(multipart("/kpi/d807/upload")
                        .file(file)
                        .param("period", "2026-12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("2026-12"))
                .andExpect(jsonPath("$.active_value").value(85.0));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_d807_digitized_records_summary"), any(Object[].class));
    }

    @Test
    void uploadRejectsMismatchedPeriodAndMultiCycleWithHttp400() throws Exception {
        // 1. Single period mismatch: file has 2025, card expects ANNUAL_2026
        byte[] mismatchBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Tong hop");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Kỳ báo cáo (*)");
            hdr.createCell(2).setCellValue("Tổng hồ sơ QA (*)");
            hdr.createCell(3).setCellValue("Hồ sơ đã số hóa (*)");
            Row r = ws.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue("2025");
            r.createCell(2).setCellValue(100);
            r.createCell(3).setCellValue(85);
            wb.write(out);
            mismatchBytes = out.toByteArray();
        }

        MockMultipartFile mismatchFile = new MockMultipartFile(
                "file", "d807_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                mismatchBytes
        );

        mockMvc.perform(multipart("/kpi/d807/upload")
                        .file(mismatchFile)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // 2. Multi-period file rejected
        byte[] multiBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Tong hop");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Kỳ báo cáo (*)");
            hdr.createCell(2).setCellValue("Tổng hồ sơ QA (*)");
            hdr.createCell(3).setCellValue("Hồ sơ đã số hóa (*)");
            Row r1 = ws.createRow(4);
            r1.createCell(0).setCellValue(1);
            r1.createCell(1).setCellValue("2025");
            r1.createCell(2).setCellValue(100);
            r1.createCell(3).setCellValue(85);
            Row r2 = ws.createRow(5);
            r2.createCell(0).setCellValue(2);
            r2.createCell(1).setCellValue("2026");
            r2.createCell(2).setCellValue(120);
            r2.createCell(3).setCellValue(100);
            wb.write(out);
            multiBytes = out.toByteArray();
        }

        MockMultipartFile multiFile = new MockMultipartFile(
                "file", "d807_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                multiBytes
        );

        mockMvc.perform(multipart("/kpi/d807/upload")
                        .file(multiFile)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(contains("INSERT INTO dbo.kpi_d807_digitized_records_summary"), any(Object[].class));
    }

    @Test
    void uploadRejectsDigitizedGreaterThanTotal() throws Exception {
        byte[] invalidBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Tong hop");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Kỳ báo cáo (*)");
            hdr.createCell(2).setCellValue("Tổng hồ sơ QA (*)");
            hdr.createCell(3).setCellValue("Hồ sơ đã số hóa (*)");
            Row r = ws.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue("2026");
            r.createCell(2).setCellValue(100);
            r.createCell(3).setCellValue(120);
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file", "d807_invalid.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                invalidBytes
        );

        mockMvc.perform(multipart("/kpi/d807/upload")
                        .file(file)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không được vượt quá")));

        verify(jdbcTemplate, never()).update(contains("INSERT INTO dbo.kpi_d807_digitized_records_summary"), any(Object[].class));
    }

    @Test
    void saveManualAndSyncEndpointsWorkCorrectly() throws Exception {
        // Reject invalid manual counts
        mockMvc.perform(post("/kpi/d807/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"digitized_records\":600,\"total_qa_records\":500}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Valid manual save
        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 3L);
        summaryRow.put("period_code", "ANNUAL_2026");
        summaryRow.put("report_period_label", "2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_qa_records", 500);
        summaryRow.put("digitized_records", 425);
        summaryRow.put("in_progress_records", 25);
        summaryRow.put("not_digitized_records", 50);
        summaryRow.put("digitization_rate", 85.00);
        summaryRow.put("source_mode", "MANUAL_DIRECT");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("batch_id", "D807_MANUAL_1");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_summary ORDER BY")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ?"), eq("ANNUAL_2026")))
                .thenReturn(Collections.emptyList());

        mockMvc.perform(post("/kpi/d807/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\",\"digitized_records\":425,\"total_qa_records\":500,\"in_progress_records\":25}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(85.0));

        // Live sync from KpiD807CalculationService
        JSONObject syncRes = new JSONObject();
        syncRes.put("status", "SUCCESS");
        syncRes.put("total_proofs", 500);
        syncRes.put("digitized_proofs", 425);
        syncRes.put("actual_value", 85.0);
        syncRes.put("notes", "Tự động cập nhật từ hệ thống quản lý minh chứng kiểm định: 425/500 hồ sơ QA đã số hóa (85.0%)");
        when(kpiD807CalculationService.calculateAndSaveD807(isNull())).thenReturn(syncRes);

        mockMvc.perform(post("/kpi/d807/sync")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2026\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));
    }
}
