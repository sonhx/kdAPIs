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
class KpiK605ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private KpiK605CalculationService kpiK605CalculationService;

    @InjectMocks
    private KpiK605Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void shortFormTemplateHasTwoSheetsThreeColumnsAndNoFormulas() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/k605/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet summarySheet = wb.getSheetAt(0);
            assertEquals(
                "Biểu mẫu nhập liệu KPI K6.05 — TỶ LỆ MINH CHỨNG QA ĐƯỢC SỐ HÓA",
                summarySheet.getRow(1).getCell(0).getStringCellValue()
            );

            Row header = summarySheet.getRow(3);
            assertNotNull(header);
            assertEquals("Năm", header.getCell(0).getStringCellValue());
            assertEquals("Tổng hồ sơ QA", header.getCell(1).getStringCellValue());
            assertEquals("Hồ sơ đã số hóa", header.getCell(2).getStringCellValue());
            assertTrue(header.getCell(3) == null || header.getCell(3).getStringCellValue().isEmpty());

            for (int r = 0; r <= summarySheet.getLastRowNum(); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }
        }
    }

    @Test
    void longFormTemplateUsesShortFormStructure() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/k605/template?long_form=true"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] content = res.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(content);
        assertNotNull(meta);
        assertEquals(KpiTemplateProfileHelper.PROFILE_LONG, meta.profile);
        assertTrue(meta.kpiCodes.contains("K6.05"));

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet summarySheet = wb.getSheet("Tong hop");
            Row header = summarySheet.getRow(3);
            assertNotNull(header);
            assertEquals("Năm", header.getCell(0).getStringCellValue());
            assertEquals("Tổng hồ sơ QA", header.getCell(1).getStringCellValue());
            assertEquals("Hồ sơ đã số hóa", header.getCell(2).getStringCellValue());
            assertTrue(header.getCell(3) == null || header.getCell(3).getStringCellValue().isEmpty());

            for (int r = 0; r <= summarySheet.getLastRowNum(); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }
        }
    }

    @Test
    void uploadShortFormSummaryPersistsAggregatedCountsAndIgnoresHuongdan() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/k605/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes))) {
            Sheet summarySheet = wb.getSheet("Tong hop");
            Row row5 = summarySheet.getRow(4);
            row5.getCell(0).setCellValue("2026");
            row5.createCell(1).setCellValue(500);
            row5.createCell(2).setCellValue(425);
            wb.write(out);
        }

        List<Map<String, Object>> savedSummary = new ArrayList<>();
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_summary"), any(Object[].class)))
            .thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 1);
                m.put("period_code", args[1]);
                m.put("report_period_label", args[2]);
                m.put("row_order", args[3]);
                m.put("total_qa_records", args[4]);
                m.put("digitized_records", args[5]);
                m.put("in_progress_records", args[6]);
                m.put("not_digitized_records", args[7]);
                m.put("digitization_rate", args[8]);
                m.put("source_mode", args[9]);
                m.put("validation_status", args[10]);
                m.put("notes", args[11]);
                m.put("file_name", args[12]);
                m.put("uploaded_by", args[13]);
                m.put("uploaded_at", "2026-12-25 10:00:00");
                m.put("updated_at", "2026-12-25 10:00:00");
                m.put("batch_id", args[14]);
                savedSummary.add(m);
                return 1;
            });

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k605_digitized_evidence_summary")))
            .thenAnswer(inv -> savedSummary);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k605_digitized_evidence_details"), anyString()))
            .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_k605_minh_chung_qa_so_hoa.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/k605/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(85.0, json.getDouble("active_value"), 0.01);
        assertEquals(1, savedSummary.size());
        assertEquals(500, savedSummary.get(0).get("total_qa_records"));
        assertEquals(425, savedSummary.get(0).get("digitized_records"));
        assertEquals(75, savedSummary.get(0).get("not_digitized_records"));
        assertEquals(0, BigDecimal.valueOf(85.0).compareTo((BigDecimal) savedSummary.get(0).get("digitization_rate")));
        verify(jdbcTemplate, never()).batchUpdate(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_details"), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadLongFormTemplatePersistsSummaryWithoutDetailInsert() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/k605/template?long_form=true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes))) {
            Sheet summarySheet = wb.getSheet("Tong hop");
            Row row5 = summarySheet.getRow(4);
            row5.getCell(0).setCellValue("2026");
            row5.createCell(1).setCellValue(200);
            row5.createCell(2).setCellValue(150);
            wb.write(out);
        }

        List<Map<String, Object>> savedSummary = new ArrayList<>();
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_summary"), any(Object[].class)))
            .thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 1);
                m.put("period_code", args[1]);
                m.put("report_period_label", args[2]);
                m.put("row_order", args[3]);
                m.put("total_qa_records", args[4]);
                m.put("digitized_records", args[5]);
                m.put("in_progress_records", args[6]);
                m.put("not_digitized_records", args[7]);
                m.put("digitization_rate", args[8]);
                m.put("source_mode", args[9]);
                m.put("validation_status", args[10]);
                m.put("notes", args[11]);
                m.put("file_name", args[12]);
                m.put("uploaded_by", args[13]);
                m.put("uploaded_at", "2026-12-25 10:00:00");
                m.put("updated_at", "2026-12-25 10:00:00");
                m.put("batch_id", args[14]);
                savedSummary.add(m);
                return 1;
            });

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k605_digitized_evidence_summary")))
            .thenAnswer(inv -> savedSummary);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k605_digitized_evidence_details"), anyString()))
            .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_k605_minh_chung_qa_so_hoa_long.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/k605/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(75.0, json.getDouble("active_value"), 0.01);
        assertEquals(1, savedSummary.size());
        assertEquals(200, savedSummary.get(0).get("total_qa_records"));
        assertEquals(150, savedSummary.get(0).get("digitized_records"));
        assertEquals(50, savedSummary.get(0).get("not_digitized_records"));
        verify(jdbcTemplate, never()).batchUpdate(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_details"), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadLegacyDetailSheetStillAggregatesDigitizedEvidence() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            Sheet detailSheet = wb.createSheet("Danh sach minh chung QA");
            Row hdr = detailSheet.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ", "Mã minh chứng / Hồ sơ", "Tên minh chứng / Hồ sơ QA",
                "Tiêu chuẩn / Lĩnh vực QA", "Đơn vị lưu trữ / Cung cấp", "Trạng thái số hóa",
                "Định dạng lưu trữ", "Đường dẫn / Link IMS QA", "Ngày số hóa"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            Row r5 = detailSheet.createRow(4);
            r5.createCell(0).setCellValue(1);
            r5.createCell(1).setCellValue("2026");
            r5.createCell(2).setCellValue("H1.01.01.01");
            r5.createCell(3).setCellValue("Minh chứng QA 1");
            r5.createCell(6).setCellValue("Đã số hóa");

            Row r6 = detailSheet.createRow(5);
            r6.createCell(0).setCellValue(2);
            r6.createCell(1).setCellValue("2026");
            r6.createCell(2).setCellValue("H1.01.01.02");
            r6.createCell(3).setCellValue("Minh chứng QA 2");
            r6.createCell(6).setCellValue("Chưa số hóa");

            wb.createSheet("Tong hop");
            wb.createSheet("Huongdan");
            wb.write(out);
        }

        List<Map<String, Object>> savedSummary = new ArrayList<>();
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_summary"), any(Object[].class)))
            .thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 1);
                m.put("period_code", args[1]);
                m.put("report_period_label", args[2]);
                m.put("row_order", args[3]);
                m.put("total_qa_records", args[4]);
                m.put("digitized_records", args[5]);
                m.put("in_progress_records", args[6]);
                m.put("not_digitized_records", args[7]);
                m.put("digitization_rate", args[8]);
                m.put("source_mode", args[9]);
                m.put("validation_status", args[10]);
                m.put("notes", args[11]);
                m.put("file_name", args[12]);
                m.put("uploaded_by", args[13]);
                m.put("uploaded_at", "2026-12-25 10:00:00");
                m.put("updated_at", "2026-12-25 10:00:00");
                m.put("batch_id", args[14]);
                savedSummary.add(m);
                return 1;
            });

        when(jdbcTemplate.batchUpdate(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_details"), any(BatchPreparedStatementSetter.class)))
            .thenReturn(new int[]{1, 1});
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k605_digitized_evidence_summary")))
            .thenAnswer(inv -> savedSummary);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_k605_digitized_evidence_details"), anyString()))
            .thenReturn(Collections.emptyList());

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_k605_minh_chung_qa_so_hoa_long.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/k605/upload")
                .file(file)
                .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(50.0, json.getDouble("active_value"), 0.01);
        assertEquals(1, savedSummary.size());
        assertEquals(2, savedSummary.get(0).get("total_qa_records"));
        assertEquals(1, savedSummary.get(0).get("digitized_records"));
        assertEquals(1, savedSummary.get(0).get("not_digitized_records"));
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("INSERT INTO dbo.kpi_k605_digitized_evidence_details"), any(BatchPreparedStatementSetter.class));
    }
}
