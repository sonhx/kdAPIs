package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.PreparedStatement;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiG202ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiG202Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private Map<String, Object> sampleLecturer(String id, String code, String name, String unit) {
        Map<String, Object> lec = new LinkedHashMap<>();
        lec.put("personnel_id", id);
        lec.put("lecturer_code", code);
        lec.put("lecturer_name", name);
        lec.put("email", code.toLowerCase(Locale.ROOT) + "@ptit.edu.vn");
        lec.put("unit_name", unit);
        lec.put("position_title", "Giảng viên");
        return lec;
    }

    @Test
    void separateTemplatesStaticFallbackContainOnlyTargetKpi() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel"))).thenReturn(Collections.emptyList());

        byte[] g202Bytes = mockMvc.perform(get("/kpi/g202/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g202Bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Tong hop theo nam hoc", wb.getSheetName(0));
            assertEquals("Danh sach giang vien", wb.getSheetName(1));
            assertEquals("Huongdan", wb.getSheetName(2));
            Row hdr = wb.getSheetAt(0).getRow(3);
            assertTrue(hdr.getCell(3).getStringCellValue().contains("G2.02"));
            assertNull(hdr.getCell(5));
        }

        byte[] g207Bytes = mockMvc.perform(get("/kpi/g207/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207Bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            Row hdr = wb.getSheetAt(0).getRow(3);
            assertTrue(hdr.getCell(3).getStringCellValue().contains("G2.07"));
            assertNull(hdr.getCell(5));
        }
    }

    @Test
    void separateTemplatesDynamicPreFillLecturersWithSingleKpiColumns() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel")))
                .thenReturn(List.of(sampleLecturer("P01", "GV001", "Nguyễn Văn A", "Khoa CNTT1")));

        byte[] g202Bytes = mockMvc.perform(get("/kpi/g202/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g202Bytes))) {
            Sheet ws1 = wb.getSheetAt(0);
            assertTrue(ws1.getRow(4).getCell(3).getStringCellValue().contains("NVSP"));
            Sheet ws2 = wb.getSheetAt(1);
            assertEquals("Nguyễn Văn A", ws2.getRow(4).getCell(2).getStringCellValue());
            assertTrue(ws2.getRow(3).getCell(6).getStringCellValue().contains("NVSP"));
            assertNull(ws2.getRow(3).getCell(9));
        }

        byte[] g207Bytes = mockMvc.perform(get("/kpi/g207/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207Bytes))) {
            Sheet ws1 = wb.getSheetAt(0);
            assertTrue(ws1.getRow(4).getCell(3).getStringCellValue().contains("G2.07"));
            Sheet ws2 = wb.getSheetAt(1);
            assertEquals("Nguyễn Văn A", ws2.getRow(4).getCell(2).getStringCellValue());
            assertTrue(ws2.getRow(3).getCell(6).getStringCellValue().contains("G2.07"));
            assertEquals("Loại CC Ngoại ngữ", ws2.getRow(3).getCell(7).getStringCellValue());
        }
    }

    @Test
    void separateG202UploadSyncsOnlyG202AndRejectsWrongTemplateUnderG207() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel"))).thenReturn(Collections.emptyList());

        byte[] g202Template = mockMvc.perform(get("/kpi/g202/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        byte[] filledG202Bytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g202Template));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.getSheetAt(0);
            Row row = ws.getRow(4); // row 5 (1-indexed): 2026-2027
            row.getCell(1).setCellValue("2025-2026");
            row.getCell(2).setCellValue(500);
            row.getCell(3).setCellValue(450); // 90.00%
            wb.write(out);
            filledG202Bytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 10L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_lecturers", 500);
        dbRow.put("nvsp_certified_lecturers", 450);
        dbRow.put("fl_certified_lecturers", 0);
        dbRow.put("nvsp_rate", 90.00);
        dbRow.put("fl_rate", null);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_g202_gv_chung_chi_nvsp.xlsx");
        dbRow.put("batch_id", "batch-g202");
        dbRow.put("uploaded_at", "2026-12-23T10:30:00");

        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 id FROM dbo.kpi_g202_g207_summary WHERE school_year = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_summary ORDER BY")))
                .thenReturn(List.of(dbRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ?"), anyString()))
                .thenReturn(Collections.emptyList());

        MockMultipartFile g202File = new MockMultipartFile(
                "file",
                "mau_g202_gv_chung_chi_nvsp.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledG202Bytes
        );

        mockMvc.perform(multipart("/kpi/g202/upload")
                        .file(g202File)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "G2.02")
                        .param("separate", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_g202_rate").value(90.0))
                .andExpect(jsonPath("$.active_rate").value(90.0))
                .andExpect(jsonPath("$.active_g207_rate").doesNotExist());

        // G2.02 was looked up for sync; G2.07 was NEVER synced
        verify(jdbcTemplate, atLeastOnce()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.02")
        );
        verify(jdbcTemplate, never()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.07")
        );

        // Uploading G2.02 template under G2.07 separate mode must fail cleanly with 400
        mockMvc.perform(multipart("/kpi/g207/upload")
                        .file(g202File)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "G2.07")
                        .param("separate", "true"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void separateG207ManualSaveUpdatesExistingRowNonDestructivelyAndSyncsOnlyG207() throws Exception {
        Map<String, Object> existingSummary = Map.of("id", 77L);
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 77L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_lecturers", 500);
        dbRow.put("nvsp_certified_lecturers", 450);
        dbRow.put("fl_certified_lecturers", 400);
        dbRow.put("nvsp_rate", 90.00);
        dbRow.put("fl_rate", 80.00);
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập tổng hợp trực tiếp");
        dbRow.put("batch_id", "batch-g207");
        dbRow.put("uploaded_at", "2026-12-23T10:35:00");

        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 id FROM dbo.kpi_g202_g207_summary WHERE school_year = ?"), eq("2025-2026")))
                .thenReturn(List.of(existingSummary));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_summary ORDER BY")))
                .thenReturn(List.of(dbRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel"))).thenReturn(Collections.emptyList());

        String payload = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"kpi_code\":\"G2.07\",\"separate\":true,\"total_lecturers\":500,\"fl_certified_lecturers\":400}";

        mockMvc.perform(post("/kpi/g207/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_rate").value(80.0))
                .andExpect(jsonPath("$.active_g207_rate").value(80.0));

        // Verify COALESCE UPDATE was executed instead of DELETE
        verify(jdbcTemplate).update(contains("COALESCE(?, nvsp_certified_lecturers)"), any(PreparedStatementSetter.class));
        verify(jdbcTemplate, never()).update(contains("DELETE FROM dbo.kpi_g202_g207_summary"), anyString());

        verify(jdbcTemplate, atLeastOnce()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.07")
        );
        verify(jdbcTemplate, never()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.02")
        );
    }

    @Test
    void separateG202RosterSavePreservesExistingG207DetailsAndSyncsOnlyG202() throws Exception {
        Map<String, Object> existingLec = new LinkedHashMap<>();
        existingLec.put("personnel_id", "P01");
        existingLec.put("lecturer_code", "GV001");
        existingLec.put("lecturer_name", "Nguyễn Văn A");
        existingLec.put("has_nvsp_cert", false);
        existingLec.put("nvsp_cert_info", "");
        existingLec.put("has_fl_cert", true);
        existingLec.put("fl_cert_type", "IELTS");
        existingLec.put("fl_cert_level", "7.0");
        existingLec.put("fl_cert_info", "IELTS-2025");

        when(jdbcTemplate.queryForList(contains("SELECT personnel_id, lecturer_code, lecturer_name"), eq("2025-2026")))
                .thenReturn(List.of(existingLec));
        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 id FROM dbo.kpi_g202_g207_summary WHERE school_year = ?"), eq("2025-2026")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_summary ORDER BY")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("SELECT id, row_order, personnel_id"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel"))).thenReturn(Collections.emptyList());

        String payload = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"kpi_code\":\"G2.02\",\"separate\":true," +
                "\"lecturers\":[{\"personnel_id\":\"P01\",\"lecturer_code\":\"GV001\",\"lecturer_name\":\"Nguyễn Văn A\"," +
                "\"unit_name\":\"Khoa CNTT1\",\"has_nvsp_cert\":true,\"nvsp_cert_info\":\"NVSP-001\",\"has_fl_cert\":false,\"fl_cert_level\":\"\"}]}";

        mockMvc.perform(post("/kpi/g202/save-roster")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        // Capture batchUpdate setter and verify existing G2.07 fields were preserved
        ArgumentCaptor<BatchPreparedStatementSetter> captor = ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate).batchUpdate(contains("INSERT INTO dbo.kpi_g202_g207_lecturer_details"), captor.capture());
        PreparedStatement ps = mock(PreparedStatement.class);
        captor.getValue().setValues(ps, 0);
        verify(ps).setBoolean(10, true);       // has_nvsp_cert from incoming G2.02
        verify(ps).setString(11, "NVSP-001");  // nvsp_cert_info from incoming G2.02
        verify(ps).setBoolean(12, true);       // has_fl_cert preserved from existing DB row
        verify(ps).setString(13, "IELTS");     // fl_cert_type preserved
        verify(ps).setString(14, "7.0");       // fl_cert_level preserved
        verify(ps).setString(15, "IELTS-2025");// fl_cert_info preserved

        verify(jdbcTemplate, atLeastOnce()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.02")
        );
        verify(jdbcTemplate, never()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.07")
        );
    }

    @Test
    void combinedManualSaveStillSyncsBothG202AndG207() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_summary ORDER BY")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("SELECT id, row_order, personnel_id"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel"))).thenReturn(Collections.emptyList());

        String payload = "{\"period\":\"SCHOOLYEAR_2025-2026\",\"kpi_code\":\"G2.02\",\"total_lecturers\":500,\"nvsp_certified_lecturers\":450,\"fl_certified_lecturers\":400}";

        mockMvc.perform(post("/kpi/g202/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        verify(jdbcTemplate, atLeastOnce()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.02")
        );
        verify(jdbcTemplate, atLeastOnce()).queryForObject(
                contains("FROM dbo.kpi_definitions WHERE kpi_code = ?"),
                eq(Integer.class),
                eq("G2.07")
        );
    }
}
