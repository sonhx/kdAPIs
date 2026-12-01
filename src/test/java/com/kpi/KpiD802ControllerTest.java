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
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiD802ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiD802Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void templateContainsTwoDataTabsAndHuongDanTab() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/d802/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("D8.02 - Giang vien", wb.getSheetName(0));
            assertEquals("D8.03 - Sinh vien", wb.getSheetName(1));
            assertEquals("Huong dan", wb.getSheetName(2));
        }
    }

    @Test
    void uploadParsesBothTabsAndReturnsSuccess() throws Exception {
        // Download generated template, populate HK1 2025-2026 on both tabs
        byte[] templateBytes = mockMvc.perform(get("/kpi/d803/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet gvSheet = wb.getSheet("D8.02 - Giang vien");
            Row gvRow = gvSheet.getRow(6); // HK1 2025-2026
            gvRow.getCell(3).setCellValue(320); // active lecturers
            gvRow.getCell(4).setCellValue(400); // total lecturers -> 80.00%

            Sheet svSheet = wb.getSheet("D8.03 - Sinh vien");
            Row svRow = svSheet.getRow(6); // HK1 2025-2026
            svRow.getCell(3).setCellValue(12750); // active students
            svRow.getCell(4).setCellValue(15000); // total students -> 85.00%

            wb.write(out);
            filledBytes = out.toByteArray();
        }

        // Mock DB lookup & queryForList for buildDataResponse
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("semester", "HK1");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 3);
        dbRow.put("total_lecturers", 400);
        dbRow.put("active_lecturers", 320);
        dbRow.put("lecturer_rate", 80.00);
        dbRow.put("lecturer_notes", "");
        dbRow.put("total_students", 15000);
        dbRow.put("active_students", 12750);
        dbRow.put("student_rate", 85.00);
        dbRow.put("student_notes", "");
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_d802_d803_truy_cap_lms.xlsx");
        dbRow.put("batch_id", "batch-1");
        dbRow.put("uploaded_at", "2026-12-01T10:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_d802_d803_truy_cap_lms.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1")
                        .param("kpi_code", "D8.02"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_d802_rate").value(80.0))
                .andExpect(jsonPath("$.active_d803_rate").value(85.0))
                .andExpect(jsonPath("$.active_rate").value(80.0));

        verify(jdbcTemplate, atLeastOnce()).update(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadRejectsActiveGreaterThanTotal() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d802/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] invalidBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet gvSheet = wb.getSheet("D8.02 - Giang vien");
            Row gvRow = gvSheet.getRow(6);
            gvRow.getCell(3).setCellValue(500);
            gvRow.getCell(4).setCellValue(400);
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "invalid.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                invalidBytes
        );

        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void saveManualSummaryValidatesAndReturnsRates() throws Exception {
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "TERM_2025-2026_HK2");
        dbRow.put("semester", "HK2");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_lecturers", 200);
        dbRow.put("active_lecturers", 180);
        dbRow.put("lecturer_rate", 90.00);
        dbRow.put("lecturer_notes", "");
        dbRow.put("total_students", 10000);
        dbRow.put("active_students", 8800);
        dbRow.put("student_rate", 88.00);
        dbRow.put("student_notes", "");
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp trên hệ thống");
        dbRow.put("batch_id", "batch-2");
        dbRow.put("uploaded_at", "2026-12-01T10:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage ORDER BY")))
                .thenReturn(List.of(dbRow));

        String payload = """
                {
                  "period": "TERM_2025-2026_HK2",
                  "kpi_code": "D8.03",
                  "total_lecturers": 200,
                  "active_lecturers": 180,
                  "total_students": 10000,
                  "active_students": 8800
                }
                """;

        mockMvc.perform(post("/kpi/d803/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_d802_rate").value(90.0))
                .andExpect(jsonPath("$.active_d803_rate").value(88.0))
                .andExpect(jsonPath("$.active_rate").value(88.0));
    }
}
