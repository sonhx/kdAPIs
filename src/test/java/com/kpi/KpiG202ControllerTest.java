package com.kpi;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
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
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            Sheet ws = wb.getSheetAt(0);
            assertEquals("BIỂU MẪU KPI G2.02 - TỶ LỆ GV CÓ CHỨNG CHỈ NVSP", ws.getRow(1).getCell(0).getStringCellValue());
            Row hdr = ws.getRow(3);
            assertEquals("Năm học", hdr.getCell(0).getStringCellValue());
            assertEquals("Tổng số GV", hdr.getCell(1).getStringCellValue());
            assertEquals("Số GV có CC NVSP", hdr.getCell(2).getStringCellValue());
            assertNull(hdr.getCell(3));
            for (int r = 0; r <= ws.getLastRowNum(); r++) {
                Row row = ws.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }
        }

        byte[] g207Bytes = mockMvc.perform(get("/kpi/g207/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207Bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            Sheet ws = wb.getSheetAt(0);
            assertEquals("BIỂU MẪU KPI G2.07 - TỶ LỆ GV CÓ CHỨNG CHỈ NGOẠI NGỮ", ws.getRow(1).getCell(0).getStringCellValue());
            Row hdr = ws.getRow(3);
            assertEquals("Năm học", hdr.getCell(0).getStringCellValue());
            assertEquals("Tổng số GV", hdr.getCell(1).getStringCellValue());
            assertEquals("Số GV đạt chuẩn NN", hdr.getCell(2).getStringCellValue());
            assertNull(hdr.getCell(3));
            for (int r = 0; r <= ws.getLastRowNum(); r++) {
                Row row = ws.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < Math.max(row.getLastCellNum(), 0); c++) {
                    Cell cell = row.getCell(c);
                    assertFalse(cell != null && cell.getCellType() == CellType.FORMULA);
                }
            }
        }

        byte[] g207LongBytes = mockMvc.perform(get("/kpi/g207/template/separate?long_form=true"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207LongBytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Tong hop theo nam hoc", wb.getSheetName(0));
            assertEquals("Danh sach giang vien", wb.getSheetName(1));
            assertEquals("Huongdan", wb.getSheetName(2));
            Row hdr = wb.getSheetAt(0).getRow(3);
            assertEquals("Năm học", hdr.getCell(1).getStringCellValue());
            assertEquals("Tổng số GV", hdr.getCell(2).getStringCellValue());
            assertEquals("Số GV đạt chuẩn NN", hdr.getCell(3).getStringCellValue());
            assertNull(hdr.getCell(4));
            Row rosterHdr = wb.getSheetAt(1).getRow(3);
            assertEquals("Đạt chuẩn NN?", rosterHdr.getCell(6).getStringCellValue());
            assertEquals("Số hiệu / Ngày cấp CC NN", rosterHdr.getCell(9).getStringCellValue());
            assertNull(rosterHdr.getCell(10));
        }
    }

    @Test
    void separateTemplatesDynamicPreFillLecturersWithSingleKpiColumns() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel")))
                .thenReturn(List.of(sampleLecturer("P01", "GV001", "Nguyễn Văn A", "Khoa CNTT1")));

        byte[] g202Bytes = mockMvc.perform(get("/kpi/g202/template/separate?long_form=true"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g202Bytes))) {
            Sheet ws1 = wb.getSheetAt(0);
            assertTrue(ws1.getRow(4).getCell(3).getStringCellValue().contains("NVSP"));
            Sheet ws2 = wb.getSheetAt(1);
            assertEquals("Nguyễn Văn A", ws2.getRow(4).getCell(2).getStringCellValue());
            assertEquals("Có CC NVSP?", ws2.getRow(3).getCell(5).getStringCellValue());
            assertTrue(ws2.getRow(3).getCell(6).getStringCellValue().contains("Thông tin CC NVSP"));
            assertNull(ws2.getRow(3).getCell(7));
        }

        byte[] g207ShortBytes = mockMvc.perform(get("/kpi/g207/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207ShortBytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Tong hop", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
        }

        byte[] g207Bytes = mockMvc.perform(get("/kpi/g207/template/separate?long_form=true"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207Bytes))) {
            Sheet ws1 = wb.getSheetAt(0);
            String ws1Title = ws1.getRow(0).getCell(0).getStringCellValue();
            assertEquals("BIỂU MẪU KPI G2.07 - TỶ LỆ GV CÓ CHỨNG CHỈ NGOẠI NGỮ", ws1Title);
            assertFalse(ws1Title.contains("(P. TCCB-LĐ)"));
            assertEquals("Năm học", ws1.getRow(4).getCell(1).getStringCellValue());
            assertEquals("Tổng số GV", ws1.getRow(4).getCell(2).getStringCellValue());
            assertEquals("Số GV đạt chuẩn NN", ws1.getRow(4).getCell(3).getStringCellValue());
            assertNull(ws1.getRow(4).getCell(4));
            assertNull(ws1.getRow(5).getCell(4));
            Sheet ws2 = wb.getSheetAt(1);
            assertEquals("Nguyễn Văn A", ws2.getRow(4).getCell(2).getStringCellValue());
            assertEquals("Đạt chuẩn NN?", ws2.getRow(3).getCell(6).getStringCellValue());
            assertEquals("Loại CC Ngoại ngữ", ws2.getRow(3).getCell(7).getStringCellValue());
            assertEquals("Số hiệu / Ngày cấp CC NN", ws2.getRow(3).getCell(9).getStringCellValue());
            assertNull(ws2.getRow(3).getCell(10));
            assertNull(ws2.getRow(4).getCell(10));
            Sheet ws3 = wb.getSheetAt(2);
            assertFalse(ws3.getRow(0).getCell(0).getStringCellValue().contains("(P. TCCB-LĐ)"));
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
            row.getCell(0).setCellValue("2025-2026");
            (row.getCell(1) != null ? row.getCell(1) : row.createCell(1)).setCellValue(500);
            (row.getCell(2) != null ? row.getCell(2) : row.createCell(2)).setCellValue(450); // 90.00%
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

    @Test
    void separateG207DynamicTemplateUploadParsesSummaryAndRosterWithoutRemovedColumns() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.personnel")))
                .thenReturn(List.of(
                        sampleLecturer("P01", "GV001", "Nguyễn Văn A", "Khoa CNTT1"),
                        sampleLecturer("P02", "GV002", "Trần Thị B", "Khoa VT1")
                ));

        byte[] g207ShortTemplate = mockMvc.perform(get("/kpi/g207/template/separate"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        // 0. Default short-form upload (Tong hop: Năm học | Tổng số GV | Số GV đạt chuẩn NN)
        byte[] shortFilled;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207ShortTemplate));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws1 = wb.getSheetAt(0);
            Row row = ws1.getRow(4);
            row.getCell(0).setCellValue("2025-2026");
            (row.getCell(1) != null ? row.getCell(1) : row.createCell(1)).setCellValue(200);
            (row.getCell(2) != null ? row.getCell(2) : row.createCell(2)).setCellValue(160);
            wb.write(out);
            shortFilled = out.toByteArray();
        }

        byte[] g207Template = mockMvc.perform(get("/kpi/g207/template/separate?long_form=true"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        // 1. Summary-only upload using the long-form G2.07 layout
        byte[] summaryFilled;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207Template));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws1 = wb.getSheetAt(0);
            Row row = ws1.getRow(8); // 2025-2026
            row.getCell(2).setCellValue(200);
            row.getCell(3).setCellValue(160);
            wb.write(out);
            summaryFilled = out.toByteArray();
        }

        Map<String, Object> dbRowSummary = new LinkedHashMap<>();
        dbRowSummary.put("id", 81L);
        dbRowSummary.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRowSummary.put("school_year", "2025-2026");
        dbRowSummary.put("row_order", 1);
        dbRowSummary.put("total_lecturers", 200);
        dbRowSummary.put("nvsp_certified_lecturers", 0);
        dbRowSummary.put("fl_certified_lecturers", 160);
        dbRowSummary.put("nvsp_rate", null);
        dbRowSummary.put("fl_rate", 80.00);
        dbRowSummary.put("source_mode", "EXCEL_UPLOAD");
        dbRowSummary.put("validation_status", "OK");
        dbRowSummary.put("notes", "");
        dbRowSummary.put("file_name", "mau_g207_gv_chung_chi_ngoai_ngu.xlsx");
        dbRowSummary.put("batch_id", "batch-g207-summary");
        dbRowSummary.put("uploaded_at", "2026-12-25T10:00:00");

        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 id FROM dbo.kpi_g202_g207_summary WHERE school_year = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_summary ORDER BY")))
                .thenReturn(List.of(dbRowSummary));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g202_g207_lecturer_details WHERE school_year = ?"), anyString()))
                .thenReturn(Collections.emptyList());

        MockMultipartFile shortFile = new MockMultipartFile(
                "file",
                "mau_g207_gv_chung_chi_ngoai_ngu.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                shortFilled
        );

        mockMvc.perform(multipart("/kpi/g207/upload")
                        .file(shortFile)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "G2.07")
                        .param("separate", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_g207_rate").value(80.0))
                .andExpect(jsonPath("$.active_rate").value(80.0));

        MockMultipartFile summaryFile = new MockMultipartFile(
                "file",
                "mau_g207_gv_chung_chi_ngoai_ngu_long.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                summaryFilled
        );

        mockMvc.perform(multipart("/kpi/g207/upload")
                        .file(summaryFile)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "G2.07")
                        .param("separate", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_g207_rate").value(80.0))
                .andExpect(jsonPath("$.active_rate").value(80.0));

        // 2. Roster-filled upload using the new G2.07 layout (no ID hệ thống column)
        byte[] rosterFilled;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(g207Template));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws2 = wb.getSheetAt(1);
            ws2.getRow(4).getCell(6).setCellValue("Đạt");
            ws2.getRow(4).getCell(7).setCellValue("IELTS");
            ws2.getRow(4).getCell(8).setCellValue("7.0");
            ws2.getRow(5).getCell(6).setCellValue("Chưa đạt");
            wb.write(out);
            rosterFilled = out.toByteArray();
        }

        MockMultipartFile rosterFile = new MockMultipartFile(
                "file",
                "mau_g207_gv_chung_chi_ngoai_ngu.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                rosterFilled
        );

        mockMvc.perform(multipart("/kpi/g207/upload")
                        .file(rosterFile)
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("kpi_code", "G2.07")
                        .param("separate", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.lecturer_detail_count").value(2));
    }
}
