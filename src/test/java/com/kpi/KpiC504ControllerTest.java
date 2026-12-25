package com.kpi;

import org.apache.poi.ss.usermodel.*;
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
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiC504ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiC504Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private byte[] fillShortFormWorkbook(String year, Object totalVal, Object onTimeVal) throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/c504/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheet("Tong hop");
            Row r5 = ws.getRow(4);
            Cell cYear = r5.getCell(0) != null ? r5.getCell(0) : r5.createCell(0);
            cYear.setCellValue(year);

            Cell cTotal = r5.getCell(1) != null ? r5.getCell(1) : r5.createCell(1);
            if (totalVal instanceof Number num) {
                cTotal.setCellValue(num.doubleValue());
            } else if (totalVal instanceof String s) {
                cTotal.setCellValue(s);
            } else {
                cTotal.setBlank();
            }

            Cell cOnTime = r5.getCell(2) != null ? r5.getCell(2) : r5.createCell(2);
            if (onTimeVal instanceof Number num) {
                cOnTime.setCellValue(num.doubleValue());
            } else if (onTimeVal instanceof String s) {
                cOnTime.setCellValue(s);
            } else {
                cOnTime.setBlank();
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    private void stubSummaryCapture(List<Map<String, Object>> savedSummary) {
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_c504_sar_summary"), any(Object[].class)))
            .thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 1);
                m.put("period_code", args[1]);
                m.put("report_period_label", args[2]);
                m.put("row_order", args[3]);
                m.put("total_sar_reports", args[4]);
                m.put("on_time_sar_count", args[5]);
                m.put("late_sar_count", args[6]);
                m.put("not_updated_count", args[7]);
                m.put("on_time_rate", args[8]);
                m.put("source_mode", args[9]);
                m.put("validation_status", args[10]);
                m.put("notes", args[11]);
                m.put("file_name", args[12]);
                m.put("uploaded_by", args[13]);
                m.put("batch_id", args[14]);
                m.put("uploaded_at", "2026-12-25 14:00:00");
                savedSummary.add(m);
                return 1;
            });

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c504_sar_summary")))
            .thenAnswer(inv -> savedSummary);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_c504_sar_details"), anyString()))
            .thenReturn(Collections.emptyList());
    }

    @Test
    void shortFormTemplateHasTwoSheetsExactTitleThreeHeadersNoFormulasAndValidations() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/c504/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertNull(wb.getSheet("Danh sach bao cao SAR"));

            Sheet ws = wb.getSheet("Tong hop");
            assertEquals(
                "Biểu mẫu nhập liệu KPI C5.04 — SỐ BÁO CÁO TỰ ĐÁNH GIÁ (SAR) ĐƯỢC CẬP NHẬT ĐÚNG KỲ",
                ws.getRow(1).getCell(0).getStringCellValue()
            );

            Row header = ws.getRow(3);
            assertNotNull(header);
            assertEquals("Năm", header.getCell(0).getStringCellValue());
            assertEquals("Tổng số báo cáo SAR", header.getCell(1).getStringCellValue());
            assertEquals("Số SAR đúng hạn", header.getCell(2).getStringCellValue());
            assertTrue(header.getCell(3) == null || header.getCell(3).getCellType() == CellType.BLANK);

            for (int r = 0; r <= ws.getLastRowNum(); r++) {
                Row row = ws.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }

            List<? extends DataValidation> validations = ws.getDataValidations();
            assertFalse(validations.isEmpty());
            boolean hasCustom = validations.stream()
                .anyMatch(v -> v.getValidationConstraint().getValidationType() == DataValidationConstraint.ValidationType.FORMULA);
            boolean hasWhole = validations.stream()
                .anyMatch(v -> v.getValidationConstraint().getValidationType() == DataValidationConstraint.ValidationType.INTEGER);
            assertTrue(hasCustom, "Expected custom yyyy validation on Năm column");
            assertTrue(hasWhole, "Expected whole-number validation on count columns");
        }
    }

    @Test
    void longFormTemplateHasThreeSheetsAndSevenSummaryColumnsWithFormulas() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/c504/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Danh sach bao cao SAR", wb.getSheetName(0));
            assertEquals("Tong hop", wb.getSheetName(1));
            assertEquals("Huongdan", wb.getSheetName(2));

            Sheet summarySheet = wb.getSheet("Tong hop");
            Row header = summarySheet.getRow(3);
            assertNotNull(header);
            assertEquals("STT", header.getCell(0).getStringCellValue());
            assertEquals("Năm / Kỳ (*)", header.getCell(1).getStringCellValue());
            assertEquals("Tổng số báo cáo SAR", header.getCell(2).getStringCellValue());
            assertEquals("Số SAR đúng hạn (C5.04)", header.getCell(3).getStringCellValue());
            assertEquals("Số SAR trễ hạn", header.getCell(4).getStringCellValue());
            assertEquals("Số SAR chưa cập nhật", header.getCell(5).getStringCellValue());
            assertEquals("Tỷ lệ đúng hạn (%)", header.getCell(6).getStringCellValue());

            Row row5 = summarySheet.getRow(4);
            assertNotNull(row5);
            for (int c = 2; c <= 5; c++) {
                assertEquals(CellType.FORMULA, row5.getCell(c).getCellType());
                assertTrue(row5.getCell(c).getCellFormula().contains("COUNTIFS"));
            }
            assertEquals(CellType.FORMULA, row5.getCell(6).getCellType());
        }
    }

    @Test
    void uploadValidShortFormSucceeds() throws Exception {
        List<Map<String, Object>> savedSummary = new ArrayList<>();
        stubSummaryCapture(savedSummary);

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_c504_bao_cao_sar_dung_ky.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            fillShortFormWorkbook("2026", 10, 8)
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/c504/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(8, json.getInt("active_value"));
        assertEquals(0, json.getInt("parsed_detail_count"));
        assertEquals(1, savedSummary.size());
        assertEquals(10, savedSummary.get(0).get("total_sar_reports"));
        assertEquals(8, savedSummary.get(0).get("on_time_sar_count"));
        assertEquals(2, savedSummary.get(0).get("not_updated_count"));
    }

    @Test
    void uploadShortFormRejectsInvalidYearFormats() throws Exception {
        for (String badYear : List.of("2025-2026", "26", "abc")) {
            MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_c504_bao_cao_sar_dung_ky.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                fillShortFormWorkbook(badYear, 10, 8)
            );
            mockMvc.perform(multipart("/kpi/c504/upload")
                    .file(file)
                    .param("period", "ANNUAL_2026"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("ERROR"));
        }
    }

    @Test
    void uploadShortFormRejectsNonIntegerOrNegativeValues() throws Exception {
        Object[][] badPairs = {
            {10.5, 8},
            {10, 7.2},
            {-1, 0},
            {10, "abc"}
        };
        for (Object[] pair : badPairs) {
            MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_c504_bao_cao_sar_dung_ky.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                fillShortFormWorkbook("2026", pair[0], pair[1])
            );
            mockMvc.perform(multipart("/kpi/c504/upload")
                    .file(file)
                    .param("period", "ANNUAL_2026"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value("ERROR"));
        }
    }

    @Test
    void uploadShortFormRejectsOnTimeGreaterThanTotal() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_c504_bao_cao_sar_dung_ky.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            fillShortFormWorkbook("2026", 5, 8)
        );
        mockMvc.perform(multipart("/kpi/c504/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void uploadValidLongFormAggregatesDetails() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/c504/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes))) {
            Sheet detailSheet = wb.getSheet("Danh sach bao cao SAR");
            Row r5 = detailSheet.getRow(4);
            r5.getCell(1).setCellValue("2026");
            r5.getCell(2).setCellValue("SAR-01");
            r5.getCell(3).setCellValue("Báo cáo SAR CTĐT CNTT");
            r5.getCell(4).setCellValue("Công nghệ thông tin");
            r5.getCell(5).setCellValue("CTĐT");
            r5.getCell(6).setCellValue("30/06/2026");
            r5.getCell(7).setCellValue("25/06/2026");
            r5.getCell(8).setCellValue("Nguyễn Văn A");

            Row r6 = detailSheet.getRow(5);
            r6.getCell(1).setCellValue("2026");
            r6.getCell(2).setCellValue("SAR-02");
            r6.getCell(3).setCellValue("Báo cáo SAR CSGD");
            r6.getCell(4).setCellValue("Học viện CNBCVT");
            r6.getCell(5).setCellValue("CSGD");
            r6.getCell(6).setCellValue("30/06/2026");
            r6.getCell(7).setCellValue("05/07/2026");
            r6.getCell(8).setCellValue("Trần Thị B");

            wb.write(out);
        }

        List<Map<String, Object>> savedSummary = new ArrayList<>();
        stubSummaryCapture(savedSummary);
        when(jdbcTemplate.batchUpdate(startsWith("INSERT INTO dbo.kpi_c504_sar_details"), any(BatchPreparedStatementSetter.class)))
            .thenReturn(new int[]{1, 1});

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_c504_bao_cao_sar_dung_ky_long.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/c504/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(1, json.getInt("active_value"));
        assertEquals(2, json.getInt("parsed_detail_count"));
        assertEquals(1, savedSummary.size());
        assertEquals(2, savedSummary.get(0).get("total_sar_reports"));
        assertEquals(1, savedSummary.get(0).get("on_time_sar_count"));
        assertEquals(1, savedSummary.get(0).get("late_sar_count"));
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("INSERT INTO dbo.kpi_c504_sar_details"), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void saveManualRejectsDecimalValues() throws Exception {
        String payload = """
            {
              "period": "ANNUAL_2026",
              "on_time_sar_count": 3.5,
              "total_sar_reports": 10
            }
            """;

        mockMvc.perform(post("/kpi/c504/save")
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }
}
