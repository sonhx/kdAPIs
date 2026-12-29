package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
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
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiG204ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiG204Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private String fillHex(Cell cell) {
        if (cell == null || cell.getCellStyle() == null) return "";
        Color c = cell.getCellStyle().getFillForegroundColorColor();
        if (c instanceof XSSFColor xc && xc.getARGBHex() != null) {
            return xc.getARGBHex().toUpperCase(Locale.ROOT);
        }
        return "";
    }

    @Test
    void longFormDynamicTemplateMatchesStandardPtitThemeAndMetadata() throws Exception {
        List<Map<String, Object>> scopeOrgs = List.of(
            Map.of("org_id", "org-kat1", "org_code", "KAT1", "org_name", "Khoa An toàn thông tin"),
            Map.of("org_id", "org-kcn1", "org_code", "KCN1", "org_name", "Khoa Công nghệ thông tin 1")
        );
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g204_scope_orgs WHERE is_active = 1")))
            .thenReturn(scopeOrgs);

        MvcResult res = mockMvc.perform(get("/kpi/g204/template")
                .param("prefill", "true")
                .param("period", "SCHOOLYEAR_2026-2027"))
            .andExpect(status().isOk())
            .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();

        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(bytes);
        assertNotNull(meta);
        assertEquals("LONG", meta.profile);
        assertTrue(meta.kpiCodes.contains("G2.04"));

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("G2.04 - GV huong dan DATN", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet ws = wb.getSheetAt(0);
            assertEquals("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG", ws.getRow(0).getCell(0).getStringCellValue());
            assertEquals(
                "Biểu mẫu nhập liệu KPI G2.04 — TỶ LỆ GIẢNG VIÊN HƯỚNG DẪN ĐỒ ÁN TỐT NGHIỆP",
                ws.getRow(1).getCell(0).getStringCellValue()
            );

            Row hdr = ws.getRow(3);
            assertEquals("FF1E3A8A", fillHex(hdr.getCell(0)));
            assertEquals("FF1E3A8A", fillHex(hdr.getCell(3)));
            assertEquals("FF0F766E", fillHex(hdr.getCell(4)));
            assertEquals("FF0F766E", fillHex(hdr.getCell(5)));

            Row dataRow = ws.getRow(4);
            assertEquals("2026-2027", dataRow.getCell(1).getStringCellValue());
            assertEquals("KAT1", dataRow.getCell(2).getStringCellValue());
            assertEquals("FFFFFFFF", fillHex(dataRow.getCell(3)));
            assertEquals("FFFEF9C3", fillHex(dataRow.getCell(4)));
            assertEquals("FFFEF9C3", fillHex(dataRow.getCell(5)));

            Row dataRow2 = ws.getRow(5);
            assertEquals("FFF8FAFC", fillHex(dataRow2.getCell(3)));

            List<? extends DataValidation> dvs = ws.getDataValidations();
            assertEquals(1, dvs.size());
            assertEquals("custom", dvs.get(0).getValidationConstraint().getValidationType() == DataValidationConstraint.ValidationType.FORMULA ? "custom" : "other");
            assertTrue(dvs.get(0).getValidationConstraint().getFormula1().contains("LEN(B5)=9"));

            Sheet guide = wb.getSheet("Huongdan");
            assertEquals("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG", guide.getRow(0).getCell(0).getStringCellValue());
            assertEquals("FF1E3A8A", fillHex(guide.getRow(1).getCell(0)));
            assertEquals("FF1E3A8A", fillHex(guide.getRow(1).getCell(1)));
            assertEquals("1. HƯỚNG DẪN NHẬP LIỆU & QUY ĐỊNH CHUNG", guide.getRow(3).getCell(0).getStringCellValue());
            assertEquals("FFDBEAFE", fillHex(guide.getRow(3).getCell(0)));
            assertEquals("FFDBEAFE", fillHex(guide.getRow(3).getCell(1)));

            boolean foundPolicy = false;
            for (int r = 4; r <= guide.getLastRowNum(); r++) {
                Row row = guide.getRow(r);
                if (row != null && row.getCell(0) != null && "Quy tắc kỳ báo cáo".equals(row.getCell(0).getStringCellValue())) {
                    assertEquals("FFFFFBEB", fillHex(row.getCell(0)));
                    foundPolicy = true;
                }
            }
            assertTrue(foundPolicy);
        }
    }

    @Test
    void uploadParsesGeneratedLongFormTemplate() throws Exception {
        List<Map<String, Object>> scopeOrgs = List.of(
            Map.of("org_id", "org-kat1", "org_code", "KAT1", "org_name", "Khoa An toàn thông tin", "org_short_name", "ATTT")
        );
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g204_scope_orgs WHERE is_active = 1")))
            .thenReturn(scopeOrgs);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g204_period_status"), anyString()))
            .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g204_dept_submissions WHERE period_code = ? AND org_id = ?"), anyString(), anyString()))
            .thenReturn(Collections.emptyList());
        when(jdbcTemplate.update(startsWith("INSERT INTO dbo.kpi_g204_dept_submissions"), any(PreparedStatementSetter.class)))
            .thenReturn(1);
        when(jdbcTemplate.queryForObject(contains("COUNT(*) FROM dbo.kpi_g204_period_status"), eq(Integer.class), anyString()))
            .thenReturn(0);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g204_dept_submissions WHERE period_code = ?"), anyString()))
            .thenReturn(Collections.emptyList());

        byte[] templateBytes = mockMvc.perform(get("/kpi/g204/template")
                .param("prefill", "true")
                .param("period", "SCHOOLYEAR_2026-2027"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes))) {
            Sheet ws = wb.getSheet("G2.04 - GV huong dan DATN");
            Row r5 = ws.getRow(4);
            r5.getCell(4).setCellValue(18);
            r5.getCell(5).setCellValue(25);
            wb.write(out);
        }

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "mau_g204_gv_huong_dan_datn.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/kpi/g204/upload")
                .file(file)
                .param("period", "SCHOOLYEAR_2026-2027"))
            .andExpect(status().isOk())
            .andReturn();

        JSONObject json = new JSONObject(uploadRes.getResponse().getContentAsString());
        assertEquals("SUCCESS", json.getString("status"));
        assertEquals(1, json.getInt("uploaded_count"));
        verify(jdbcTemplate, times(1)).update(startsWith("INSERT INTO dbo.kpi_g204_dept_submissions"), any(PreparedStatementSetter.class));
    }
}
