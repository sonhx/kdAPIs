package com.kpi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KpiAssignmentDepartmentSystemTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private com.notification.NotificationExtend notificationExtend;

    @InjectMocks
    private kpiExtend kpiExtendService;

    @BeforeEach
    void setUp() {
        kpiExtendService.invalidateKpisWithAssignmentsCache();
    }

    @Test
    void saveAssignmentEnforcesLockedSystemForBackendScheduledKpiWhileUpdatingDepartment() {
        when(jdbcTemplate.queryForObject(
                contains("SELECT TOP 1 kpi_code FROM kpi_definitions"),
                eq(String.class),
                eq(15)))
                .thenReturn("N3.03");
        when(jdbcTemplate.queryForObject(
                contains("SELECT COUNT(*) FROM kpi_assignments WHERE kpi_id = ? AND role = ?"),
                eq(Integer.class),
                eq(15),
                eq("A")))
                .thenReturn(1);
        when(jdbcTemplate.update(
                contains("update_mode = ?, source_system = ?, sync_frequency = ?"),
                eq("DEPT_KHCN"),
                eq("admin-1"),
                eq("AUTOMATED"),
                eq("OPENALEX_SCOPUS_WOS"),
                eq("MONTHLY"),
                eq(15),
                eq("A")))
                .thenReturn(1);
        when(jdbcTemplate.queryForObject(
                contains("SELECT TOP 1 assignment_id FROM kpi_assignments"),
                eq(Integer.class),
                eq(15),
                eq("A")))
                .thenReturn(99);

        // Even if caller passes MANUAL and a different source_system, server enforces N3.03's locked system
        JSONObject res = kpiExtendService.saveAssignment(
                15, "DEPT_KHCN", "A", "admin-1", null, false, "MANUAL", "SIS", "DAILY");

        assertEquals(200, res.getInt("code"));
        assertEquals(99, res.getInt("assignment_id"));
        verify(jdbcTemplate).update(
                contains("update_mode = ?, source_system = ?, sync_frequency = ?"),
                eq("DEPT_KHCN"),
                eq("admin-1"),
                eq("AUTOMATED"),
                eq("OPENALEX_SCOPUS_WOS"),
                eq("MONTHLY"),
                eq(15),
                eq("A"));
    }

    @Test
    void saveAssignmentAllowsNonFixedKpiToToggleAutomatedAndManualWhileKeepingDepartment() {
        when(jdbcTemplate.queryForObject(
                contains("SELECT TOP 1 kpi_code FROM kpi_definitions"),
                eq(String.class),
                eq(42)))
                .thenReturn("D8.01");
        when(jdbcTemplate.queryForObject(
                contains("SELECT COUNT(*) FROM kpi_assignments WHERE kpi_id = ? AND role = ?"),
                eq(Integer.class),
                eq(42),
                eq("A")))
                .thenReturn(1);
        when(jdbcTemplate.queryForObject(
                contains("SELECT TOP 1 assignment_id FROM kpi_assignments"),
                eq(Integer.class),
                eq(42),
                eq("A")))
                .thenReturn(120);

        // 1. Switch non-fixed KPI to LMS_MOODLE with governing department
        when(jdbcTemplate.update(
                contains("update_mode = ?, source_system = ?, sync_frequency = ?"),
                eq("DEPT_GV"),
                eq("admin-1"),
                eq("AUTOMATED"),
                eq("LMS_MOODLE"),
                eq("MONTHLY"),
                eq(42),
                eq("A")))
                .thenReturn(1);

        JSONObject autoRes = kpiExtendService.saveAssignment(
                42, "DEPT_GV", "A", "admin-1", null, false, "AUTOMATED", "LMS_MOODLE", "MONTHLY");
        assertEquals(200, autoRes.getInt("code"));

        // 2. Switch back to MANUAL — clears source_system/sync_frequency/sync_status while preserving department_id
        when(jdbcTemplate.update(
                contains("source_system = NULL, sync_frequency = NULL, sync_status = NULL"),
                eq("DEPT_GV"),
                eq("admin-1"),
                eq("MANUAL"),
                eq(42),
                eq("A")))
                .thenReturn(1);

        JSONObject manualRes = kpiExtendService.saveAssignment(
                42, "DEPT_GV", "A", "admin-1", null, false, "MANUAL", null, null);
        assertEquals(200, manualRes.getInt("code"));
        verify(jdbcTemplate).update(
                contains("source_system = NULL, sync_frequency = NULL, sync_status = NULL"),
                eq("DEPT_GV"),
                eq("admin-1"),
                eq("MANUAL"),
                eq(42),
                eq("A"));
    }

    @Test
    void saveAssignmentRoleCWithEmptyAssignedToDeletesSpecialistInsteadOfFallingBack() {
        when(jdbcTemplate.queryForObject(
                contains("SELECT TOP 1 assignment_id FROM kpi_assignments WHERE kpi_id = ? AND role = 'A' AND department_id = ?"),
                eq(Integer.class),
                eq(15),
                eq("DEPT_KHCN")))
                .thenReturn(99);
        when(jdbcTemplate.update(
                contains("DELETE FROM kpi_employee_assignments WHERE assignment_id = ?"),
                eq(99)))
                .thenReturn(1);

        JSONObject res = kpiExtendService.saveAssignment(
                15, "DEPT_KHCN", "C", "leader-1", "", false, null, null, null);

        assertEquals(200, res.getInt("code"));
        verify(jdbcTemplate).update("DELETE FROM kpi_employee_assignments WHERE assignment_id = ?", 99);
        verify(jdbcTemplate, never()).update(contains("INSERT INTO kpi_employee_assignments"), any(Object[].class));
    }

    @Test
    void getKpisWithAssignmentsPopulatesTopLevelSystemFieldsForNonFixedAutomatedKpi() {
        Map<String, Object> kpiRow = new HashMap<>();
        kpiRow.put("kpi_id", 42);
        kpiRow.put("kpi_code", "D8.01");
        kpiRow.put("kpi_name", "Tỷ lệ học phần quản lý trên LMS");
        kpiRow.put("category", "D – Chất lượng số & Dữ liệu");
        kpiRow.put("unit", "%");
        kpiRow.put("measurement", "HP LMS / Tổng HP × 100%");
        kpiRow.put("source", "LMS");
        kpiRow.put("cycle", "Học kỳ");
        kpiRow.put("weight", 1.0);
        kpiRow.put("target", 90.0);
        kpiRow.put("target_rationale", "");
        kpiRow.put("vertex_name", "D");

        Map<String, Object> assignRow = new HashMap<>();
        assignRow.put("assignment_id", 120);
        assignRow.put("kpi_id", 42);
        assignRow.put("department_id", "DEPT_GV");
        assignRow.put("department_name", "Phòng Giáo vụ");
        assignRow.put("role", "A");
        assignRow.put("assigned_by", "admin-1");
        assignRow.put("assigned_by_name", "admin@ptit.edu.vn");
        assignRow.put("assigned_by_email", "admin@ptit.edu.vn");
        assignRow.put("update_mode", "AUTOMATED");
        assignRow.put("source_system", "LMS_MOODLE");
        assignRow.put("sync_frequency", "MONTHLY");
        assignRow.put("sync_status", "SUCCESS");
        assignRow.put("allow_manual_override", 1);

        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions k WITH (NOLOCK)")))
                .thenReturn(List.of(kpiRow));
        when(jdbcTemplate.queryForList(argThat((String sql) ->
                sql != null && sql.contains("FROM kpi_assignments a WITH (NOLOCK)")
                        && sql.contains("OUTER APPLY (SELECT TOP 1 u.Email FROM users u"))))
                .thenReturn(List.of(assignRow));
        when(jdbcTemplate.queryForList(contains("FROM kpi_employee_assignments ea WITH (NOLOCK)")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points dp WITH (NOLOCK)")))
                .thenReturn(Collections.emptyList());

        JSONArray result = kpiExtendService.getKpisWithAssignments();
        assertEquals(1, result.length());

        JSONObject kpi = result.getJSONObject(0);
        assertEquals("AUTOMATED", kpi.optString("update_mode"));
        assertEquals("LMS_MOODLE", kpi.optString("source_system"));
        assertEquals("LMS Moodle", kpi.optString("source_system_label"));
        assertEquals("MONTHLY", kpi.optString("sync_frequency"));
    }

    @Test
    void resolveSourceSystemLabelMapsAllKnownCodes() {
        assertEquals("LMS Moodle", kpiExtend.resolveSourceSystemLabel("LMS_MOODLE"));
        assertEquals("Hệ thống quản lý SV (SIS)", kpiExtend.resolveSourceSystemLabel("SIS"));
        assertEquals("OpenAlex + Scopus/WoS", kpiExtend.resolveSourceSystemLabel("OPENALEX_SCOPUS_WOS"));
        assertEquals("Đồng bộ từ S-Link", kpiExtend.resolveSourceSystemLabel("PERSONNEL_DB"));
        assertEquals("CUSTOM_SYS", kpiExtend.resolveSourceSystemLabel("CUSTOM_SYS"));
        assertNull(kpiExtend.resolveSourceSystemLabel("  "));
    }
}
