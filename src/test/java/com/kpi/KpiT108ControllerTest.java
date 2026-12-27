package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiT108ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT108Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private byte[] buildT108Excel(Object[][] rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Nhập liệu T1.08");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("Học kỳ");
            hdr.createCell(1).setCellValue("Năm học");
            hdr.createCell(2).setCellValue("Tổng SV vi phạm ngưỡng");
            hdr.createCell(3).setCellValue("Số SV được cảnh báo đúng hạn");

            for (int i = 0; i < rows.length; i++) {
                Row r = ws.createRow(4 + i);
                if (rows[i][0] != null) r.createCell(0).setCellValue(String.valueOf(rows[i][0]));
                if (rows[i][1] != null) r.createCell(1).setCellValue(String.valueOf(rows[i][1]));
                if (rows[i][2] != null) r.createCell(2).setCellValue(((Number) rows[i][2]).doubleValue());
                if (rows[i][3] != null) r.createCell(3).setCellValue(((Number) rows[i][3]).doubleValue());
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private Map<String, Object> dbRow(long id, String periodCode, String semester, String schoolYear,
                                      int violating, int warned, double rate, String fileName) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("period_code", periodCode);
        m.put("semester", semester);
        m.put("school_year", schoolYear);
        m.put("row_order", 1);
        m.put("threshold_violating_students", violating);
        m.put("warned_students", warned);
        m.put("warning_rate", rate);
        m.put("warning_deadline_note", "");
        m.put("validation_status", "OK");
        m.put("notes", "");
        m.put("file_name", fileName);
        m.put("batch_id", "batch-" + id);
        m.put("uploaded_at", "2026-12-23T10:00:00");
        return m;
    }

    @Test
    void downloadTemplateAdaptsToCardPeriodWithSingleRow() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t108/template").param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] content = res.getResponse().getContentAsByteArray();
        assertTrue(content.length > 0);

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            Sheet ws = wb.getSheetAt(0);
            assertEquals("Nhập liệu T1.08", ws.getSheetName());
            Row row3 = ws.getRow(2);
            if (row3 != null && row3.getCell(0) != null) {
                assertTrue(row3.getCell(0).toString().trim().isEmpty(), "Expected Row 3 to have no formula note");
            }
            Row hdr = ws.getRow(3);
            assertNotNull(hdr);
            assertEquals(4, hdr.getLastCellNum());
            assertEquals("Học kỳ", hdr.getCell(0).getStringCellValue());
            assertEquals("Năm học", hdr.getCell(1).getStringCellValue());
            Row row5 = ws.getRow(4);
            assertNotNull(row5);
            assertEquals("HK2", row5.getCell(0).getStringCellValue());
            assertEquals("2025-2026", row5.getCell(1).getStringCellValue());
            assertNull(row5.getCell(4));
            assertNull(row5.getCell(5));
            for (int r = 5; r <= ws.getLastRowNum(); r++) {
                assertNull(ws.getRow(r), "Expected no rows after Row 5 but found row index " + r);
            }
        }
    }

    @Test
    void getDataExactPeriodReturnsOnlyCardTerm() throws Exception {
        when(jdbcTemplate.queryForList(anyString())).thenReturn(List.of(
                dbRow(1L, "TERM_2024-2025_HK1", "HK1", "2024-2025", 100, 90, 90.0, "f1.xlsx"),
                dbRow(2L, "TERM_2025-2026_HK2", "HK2", "2025-2026", 120, 114, 95.0, "f2.xlsx"),
                dbRow(3L, "TERM_2026-2027_HK1", "HK1", "2026-2027", 80, 80, 100.0, "f3.xlsx")
        ));

        mockMvc.perform(get("/kpi/t108/data")
                        .param("period", "TERM_2025-2026_HK2")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.rows", hasSize(1)))
                .andExpect(jsonPath("$.rows[0].period_code").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.active_period_code").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.active_rate").value(95.0))
                .andExpect(jsonPath("$.file_name").value("f2.xlsx"));
    }

    @Test
    void getDataExactPeriodReturnsEmptyWhenCardTermMissing() throws Exception {
        when(jdbcTemplate.queryForList(anyString())).thenReturn(List.of(
                dbRow(1L, "TERM_2024-2025_HK1", "HK1", "2024-2025", 100, 90, 90.0, "f1.xlsx"),
                dbRow(2L, "TERM_2025-2026_HK2", "HK2", "2025-2026", 120, 114, 95.0, "f2.xlsx")
        ));

        mockMvc.perform(get("/kpi/t108/data")
                        .param("period", "TERM_2026-2027_HK1")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.rows", hasSize(0)))
                .andExpect(jsonPath("$.active_row").value(nullValue()))
                .andExpect(jsonPath("$.active_rate").value(nullValue()))
                .andExpect(jsonPath("$.file_name").doesNotExist());
    }

    @Test
    void uploadMatchingCardTermSucceeds() throws Exception {
        byte[] bytes = buildT108Excel(new Object[][]{
                {"HK2", "2025-2026", 100, 95}
        });
        when(jdbcTemplate.queryForList(anyString())).thenReturn(List.of(
                dbRow(1L, "TERM_2025-2026_HK2", "HK2", "2025-2026", 100, 95, 95.0, "t108_hk2.xlsx")
        ));

        MockMultipartFile file = new MockMultipartFile("file", "t108_hk2.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.rows", hasSize(1)))
                .andExpect(jsonPath("$.active_period_code").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.active_rate").value(95.0));

        verify(jdbcTemplate, times(1)).batchUpdate(anyString(), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadMismatchedTermRejectedWithoutDbWrites() throws Exception {
        byte[] bytes = buildT108Excel(new Object[][]{
                {"HK2", "2025-2026", 100, 95}
        });
        MockMultipartFile file = new MockMultipartFile("file", "t108_hk2.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("HK2 2025-2026")))
                .andExpect(jsonPath("$.message", containsString("HK1 2025-2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).batchUpdate(anyString(), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadMultiTermRejectedWithoutDbWrites() throws Exception {
        byte[] bytes = buildT108Excel(new Object[][]{
                {"HK1", "2025-2026", 100, 95},
                {"HK2", "2025-2026", 110, 100}
        });
        MockMultipartFile file = new MockMultipartFile("file", "t108_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).batchUpdate(anyString(), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadExtraBlankRowForOtherTermRejectedWithoutDbWrites() throws Exception {
        byte[] bytes = buildT108Excel(new Object[][]{
                {"HK1", "2025-2026", 100, 95},
                {"HK2", "2025-2026", null, null}
        });
        MockMultipartFile file = new MockMultipartFile("file", "t108_extra_blank.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")))
                .andExpect(jsonPath("$.message", containsString("HK2 2025-2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).batchUpdate(anyString(), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadInvalidSemesterOrSchoolYearRejectedWithoutDbWrites() throws Exception {
        byte[] badSemBytes = buildT108Excel(new Object[][]{
                {"HK4", "2025-2026", 100, 95}
        });
        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(new MockMultipartFile("file", "t108_bad_sem.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", badSemBytes))
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("HK4")));

        byte[] badSyBytes = buildT108Excel(new Object[][]{
                {"HK1", "2025-2027", 100, 95}
        });
        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(new MockMultipartFile("file", "t108_bad_sy.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", badSyBytes))
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("2025-2027")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).batchUpdate(anyString(), any(BatchPreparedStatementSetter.class));
    }

    @Test
    void uploadDuplicateSameTermRowsRejectedWithoutDbWrites() throws Exception {
        byte[] bytes = buildT108Excel(new Object[][]{
                {"HK1", "2025-2026", 100, 90},
                {"HK1", "2025-2026", 120, 110}
        });
        MockMultipartFile file = new MockMultipartFile("file", "t108_dup.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        mockMvc.perform(multipart("/kpi/t108/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("trùng lặp")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).batchUpdate(anyString(), any(BatchPreparedStatementSetter.class));
    }
}
