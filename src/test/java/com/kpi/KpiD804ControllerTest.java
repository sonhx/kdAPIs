package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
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
class KpiD804ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiD804Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private byte[] getTemplateBytes() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/d804/template"))
                .andExpect(status().isOk())
                .andReturn();
        return res.getResponse().getContentAsByteArray();
    }

    @Test
    void templateHasQuarterYearColumnsAndNoNotesColumn() throws Exception {
        byte[] bytes = getTemplateBytes();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("D8.04 - Cap nhat Dashboard QA", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            Row headerRow = wb.getSheetAt(0).getRow(3);
            assertNotNull(headerRow);
            assertEquals(6, headerRow.getLastCellNum());
            assertEquals("STT", headerRow.getCell(0).getStringCellValue());
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Quý"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("Năm"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("cập nhật"));
            assertTrue(headerRow.getCell(4).getStringCellValue().contains("Tổng số KPI"));
            assertTrue(headerRow.getCell(5).getStringCellValue().contains("D8.04"));
            assertNull(headerRow.getCell(6));
        }
    }

    @Test
    void uploadMatchingQuarterAndYearSucceeds() throws Exception {
        byte[] templateBytes = getTemplateBytes();
        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row r = ws.getRow(4);
            r.getCell(1).setCellValue("Q4");
            r.getCell(2).setCellValue(2026);
            if (r.getCell(3) == null) r.createCell(3);
            if (r.getCell(4) == null) r.createCell(4);
            r.getCell(3).setCellValue(45);
            r.getCell(4).setCellValue(48); // 93.75%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "QUARTERLY_2026_Q4");
        dbRow.put("quarter_num", 4);
        dbRow.put("report_year", 2026);
        dbRow.put("report_period_label", "Q4/2026");
        dbRow.put("row_order", 1);
        dbRow.put("updated_kpis", 45);
        dbRow.put("total_kpis", 48);
        dbRow.put("update_rate", 93.75);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("file_name", "d804_q4_2026.xlsx");
        dbRow.put("batch_id", "batch-1");
        dbRow.put("uploaded_at", "2026-12-23T11:30:00");

        when(jdbcTemplate.queryForList("SELECT id, period_code FROM dbo.kpi_d804_dashboard_update_summary"))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d804_dashboard_update_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "d804_q4_2026.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d804/upload")
                        .file(file)
                        .param("period", "QUARTERLY_2026_Q4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("D8.04"))
                .andExpect(jsonPath("$.active_period").value("QUARTERLY_2026_Q4"))
                .andExpect(jsonPath("$.active_value").value(93.75));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_d804_dashboard_update_summary"), any(Object[].class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadMismatchedQuarterOrYearOrMultiQuarterReturns400AndWritesNothing() throws Exception {
        byte[] templateBytes = getTemplateBytes();

        // Case 1: Wrong quarter in same year (Q3/2026 uploaded into Q4/2026 card)
        byte[] wrongQuarterBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row r = ws.getRow(4);
            r.getCell(1).setCellValue("Q3");
            r.getCell(2).setCellValue(2026);
            if (r.getCell(3) == null) r.createCell(3);
            if (r.getCell(4) == null) r.createCell(4);
            r.getCell(3).setCellValue(45);
            r.getCell(4).setCellValue(48);
            wb.write(out);
            wrongQuarterBytes = out.toByteArray();
        }

        mockMvc.perform(multipart("/kpi/d804/upload")
                        .file(new MockMultipartFile("file", "q3.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", wrongQuarterBytes))
                        .param("period", "QUARTERLY_2026_Q4"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Quý 3/2026")))
                .andExpect(jsonPath("$.message", containsString("Quý 4/2026")));

        // Case 2: Wrong year in same quarter (Q4/2025 uploaded into Q4/2026 card)
        byte[] wrongYearBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row r = ws.getRow(4);
            r.getCell(1).setCellValue("Q4");
            r.getCell(2).setCellValue(2025);
            if (r.getCell(3) == null) r.createCell(3);
            if (r.getCell(4) == null) r.createCell(4);
            r.getCell(3).setCellValue(45);
            r.getCell(4).setCellValue(48);
            wb.write(out);
            wrongYearBytes = out.toByteArray();
        }

        mockMvc.perform(multipart("/kpi/d804/upload")
                        .file(new MockMultipartFile("file", "y2025.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", wrongYearBytes))
                        .param("period", "2026-Q4"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Quý 4/2025")))
                .andExpect(jsonPath("$.message", containsString("Quý 4/2026")));

        // Case 3: Multi-quarter file (Q3/2026 + Q4/2026)
        byte[] multiQuarterBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row r1 = ws.getRow(4);
            r1.getCell(1).setCellValue("Q3");
            r1.getCell(2).setCellValue(2026);
            if (r1.getCell(3) == null) r1.createCell(3);
            if (r1.getCell(4) == null) r1.createCell(4);
            r1.getCell(3).setCellValue(44);
            r1.getCell(4).setCellValue(48);

            Row r2 = ws.createRow(5);
            r2.createCell(0).setCellValue(2);
            r2.createCell(1).setCellValue("Q4");
            r2.createCell(2).setCellValue(2026);
            r2.createCell(3).setCellValue(46);
            r2.createCell(4).setCellValue(48);
            wb.write(out);
            multiQuarterBytes = out.toByteArray();
        }

        mockMvc.perform(multipart("/kpi/d804/upload")
                        .file(new MockMultipartFile("file", "multi.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", multiQuarterBytes))
                        .param("period", "QUARTERLY_2026_Q4"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void uploadRejectsUpdatedGreaterThanTotal() throws Exception {
        byte[] templateBytes = getTemplateBytes();
        byte[] invalidBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row r = ws.getRow(4);
            r.getCell(1).setCellValue("Q4");
            r.getCell(2).setCellValue(2026);
            if (r.getCell(3) == null) r.createCell(3);
            if (r.getCell(4) == null) r.createCell(4);
            r.getCell(3).setCellValue(50);
            r.getCell(4).setCellValue(48);
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        mockMvc.perform(multipart("/kpi/d804/upload")
                        .file(new MockMultipartFile("file", "invalid.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", invalidBytes))
                        .param("period", "QUARTERLY_2026_Q4"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void saveManualRejectsCycleMismatchAndSavesMatchingQuarter() throws Exception {
        String mismatchPayload = """
                {
                  "period": "QUARTERLY_2026_Q4",
                  "quarter": "Q2",
                  "year": 2026,
                  "updated_kpis": 40,
                  "total_kpis": 48
                }
                """;

        mockMvc.perform(post("/kpi/d804/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mismatchPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Quý 2/2026")))
                .andExpect(jsonPath("$.message", containsString("Quý 4/2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "QUARTERLY_2026_Q4");
        dbRow.put("quarter_num", 4);
        dbRow.put("report_year", 2026);
        dbRow.put("report_period_label", "Q4/2026");
        dbRow.put("row_order", 1);
        dbRow.put("updated_kpis", 46);
        dbRow.put("total_kpis", 48);
        dbRow.put("update_rate", 95.83);
        dbRow.put("source_mode", "MANUAL_DIRECT");
        dbRow.put("validation_status", "OK");
        dbRow.put("file_name", "");
        dbRow.put("batch_id", "batch-2");
        dbRow.put("uploaded_at", "2026-12-23T11:30:00");

        when(jdbcTemplate.queryForList("SELECT id, period_code FROM dbo.kpi_d804_dashboard_update_summary"))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d804_dashboard_update_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        String validPayload = """
                {
                  "period": "QUARTERLY_2026_Q4",
                  "quarter": "Q4",
                  "year": 2026,
                  "updated_kpis": 46,
                  "total_kpis": 48
                }
                """;

        mockMvc.perform(post("/kpi/d804/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("QUARTERLY_2026_Q4"))
                .andExpect(jsonPath("$.active_value").value(95.83));
    }
}
