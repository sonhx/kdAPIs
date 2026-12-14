package com.app;

import com.campusarea.CampusAreaExtend;
import com.minhchung.MCExtend;
import com.org.OrgExtend;
import com.session.SessionService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TreeQueryOptimizationTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private JdbcTemplate evidenceJdbcTemplate;

    @Test
    void campusAreaTreeBuildsHierarchyInSingleQueryAndGuardsCycles() {
        CampusAreaExtend service = new CampusAreaExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        Map<String, Object> root = new HashMap<>();
        root.put("ID", 1);
        root.put("ParentID", 0);
        root.put("Ten", "Main Campus");
        root.put("Loai", 1);
        root.put("OwnerType", 2);
        root.put("loai_name", "Building");
        root.put("owner_type_name", "School");
        root.put("don_vi_quan_ly_name", "Admin");
        root.put("don_vi_su_dung_name", null);

        Map<String, Object> child = new HashMap<>();
        child.put("ID", 2);
        child.put("ParentID", 1);
        child.put("Ten", "Lab A");
        child.put("Loai", 2);
        child.put("OwnerType", 0);
        child.put("loai_name", null);
        child.put("owner_type_name", null);
        child.put("don_vi_quan_ly_name", null);
        child.put("don_vi_su_dung_name", "CS Dept");

        // Self-cycle node under child to verify cycle guard
        Map<String, Object> cycleBack = new HashMap<>();
        cycleBack.put("ID", 1);
        cycleBack.put("ParentID", 2);
        cycleBack.put("Ten", "Cycle");
        cycleBack.put("Loai", 1);

        when(jdbcTemplate.queryForList(anyString())).thenReturn(List.of(root, child, cycleBack));

        JSONArray tree = service.getCampusAreaTree(0);

        verify(jdbcTemplate, times(1)).queryForList(anyString());
        assertEquals(1, tree.length());
        JSONObject rootJson = tree.getJSONObject(0);
        assertEquals(1, rootJson.getInt("id"));
        assertEquals("Building", rootJson.getString("ten_loai"));
        assertEquals("School", rootJson.getString("owner_type_name"));
        assertEquals("Admin", rootJson.getString("don_vi_quan_ly"));
        assertEquals("", rootJson.getString("don_vi_su_dung"));

        JSONArray children = rootJson.getJSONArray("children");
        assertEquals(1, children.length());
        JSONObject childJson = children.getJSONObject(0);
        assertEquals(2, childJson.getInt("id"));
        assertEquals("unknown", childJson.getString("ten_loai"));
        assertEquals("unknown", childJson.getString("owner_type_name"));
        assertEquals("CS Dept", childJson.getString("don_vi_su_dung"));
        assertEquals(0, childJson.getJSONArray("children").length());
    }

    @Test
    void campusAreaDeleteUsesSingleRecursiveCteUpdate() {
        CampusAreaExtend service = new CampusAreaExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        service.deleteCampusArea(42);

        verify(jdbcTemplate, times(1)).update(contains("WITH area_tree AS"), eq(42));
        verifyNoMoreInteractions(jdbcTemplate);
    }

    @Test
    void campusAreaUpdateConsolidatesMultipleFieldsIntoSingleUpdate() throws Exception {
        CampusAreaExtend service = new CampusAreaExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        when(jdbcTemplate.queryForObject(contains("FROM tbl_campus_area WHERE QrCode = ?"), eq(Integer.class), eq("QR-1"), eq(5)))
                .thenReturn(0);

        JSONObject req = new JSONObject();
        req.put("campus_area_id", 5);
        req.put("campus_area_name", "Room 101");
        req.put("campus_area_code", "R101");
        req.put("campus_area_objectid", "OBJ-1");
        req.put("qr_code", "QR-1");
        req.put("campus_area_ownertype", 2);
        req.put("campus_area_booking_enable", 1);

        service.updateCampusArea(req);

        verify(jdbcTemplate, times(1)).update(
                eq("UPDATE tbl_campus_area SET QrCode = ?, Ten = ?, Code = ?, ObjectID = ?, OwnerType = ?, IsBookEnabled = ? WHERE ID = ?"),
                any(Object[].class));
    }

    @Test
    void campusAreaUpdateRejectsDuplicateQrBeforeUpdating() {
        CampusAreaExtend service = new CampusAreaExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        when(jdbcTemplate.queryForObject(contains("FROM tbl_campus_area WHERE QrCode = ?"), eq(Integer.class), eq("DUP"), eq(5)))
                .thenReturn(1);

        JSONObject req = new JSONObject();
        req.put("campus_area_id", 5);
        req.put("campus_area_name", "Room 101");
        req.put("qr_code", "DUP");

        Exception ex = assertThrows(Exception.class, () -> service.updateCampusArea(req));
        assertEquals("QR code exists", ex.getMessage());
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void campusAreaAssetStatsRunsTwoQueriesAndAggregatesCorrectly() {
        CampusAreaExtend service = new CampusAreaExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        Map<String, Object> type1 = Map.of("Value", 1, "Name", "PC");
        Map<String, Object> type2 = Map.of("Value", 2, "Name", "Projector");
        when(jdbcTemplate.queryForList(contains("DEF_CAMPUS_AREA_ASSET_TYPE")))
                .thenReturn(List.of(type1, type2));

        Map<String, Object> agg1 = new HashMap<>();
        agg1.put("Loai", 1);
        agg1.put("org_id", 10);
        agg1.put("org_name", "IT Dept");
        agg1.put("org_code", "IT");
        agg1.put("total_cnt", 5);
        agg1.put("under5_cnt", 3);
        agg1.put("upper5_cnt", 2);

        Map<String, Object> aggNoOrg = new HashMap<>();
        aggNoOrg.put("Loai", 1);
        aggNoOrg.put("org_id", 0);
        aggNoOrg.put("org_name", null);
        aggNoOrg.put("org_code", null);
        aggNoOrg.put("total_cnt", 1);
        aggNoOrg.put("under5_cnt", 1);
        aggNoOrg.put("upper5_cnt", 0);

        when(jdbcTemplate.queryForList(contains("TBL_CAMPUS_AREA_ASSET"), any(Object[].class)))
                .thenReturn(List.of(agg1, aggNoOrg));

        JSONArray result = service.getAssetStatList(1);

        verify(jdbcTemplate, times(1)).queryForList(contains("DEF_CAMPUS_AREA_ASSET_TYPE"));
        verify(jdbcTemplate, times(1)).queryForList(contains("TBL_CAMPUS_AREA_ASSET"), any(Object[].class));
        assertEquals(2, result.length());

        JSONObject pc = result.getJSONObject(0);
        assertEquals(6, pc.getInt("counter"));
        assertEquals(4, pc.getInt("under5_counter"));
        assertEquals(2, pc.getInt("upper5_counter"));
        assertEquals(1, pc.getJSONArray("org_list").length());
        assertEquals("IT", pc.getJSONArray("org_list").getJSONObject(0).getString("org_code"));

        JSONObject projector = result.getJSONObject(1);
        assertEquals(0, projector.getInt("counter"));
        assertEquals(0, projector.getJSONArray("org_list").length());
    }

    @Test
    void campusAreaFeedbackListUsesSingleJoinedQueryWithFallbacks() {
        CampusAreaExtend service = new CampusAreaExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        Map<String, Object> row = new HashMap<>();
        row.put("ID", 9);
        row.put("CampusAreaID", 3);
        row.put("campus_area_name", null);
        row.put("created_by_name", "Alice");
        row.put("type_name", null);
        row.put("Comment", "Broken AC");
        row.put("ImageUrl", null);
        row.put("CreatedTime", "2026-01-01");

        when(jdbcTemplate.queryForList(contains("TBL_CAMPUS_AREA_FEEDBACK"), any(Object[].class)))
                .thenReturn(List.of(row));

        JSONArray list = service.getFeedbackList(3, null, null);

        verify(jdbcTemplate, times(1)).queryForList(contains("TBL_CAMPUS_AREA_FEEDBACK"), any(Object[].class));
        assertEquals(1, list.length());
        JSONObject item = list.getJSONObject(0);
        assertEquals("unknown", item.getString("campus_area_name"));
        assertEquals("Alice", item.getString("created_by_name"));
        assertEquals("n/a", item.getString("type_name"));
    }

    @Test
    void mcExtendLoopFrameBuildsTreeAndMcListInTwoQueries() {
        MCExtend service = new MCExtend();
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", evidenceJdbcTemplate);

        Map<String, Object> f1 = Map.of("ID", 10, "ParentID", 0, "Type", "lv", "F_INDEX", "1", "NAME", "Standard 1");
        Map<String, Object> f2 = Map.of("ID", 20, "ParentID", 10, "Type", "tc", "F_INDEX", "1.1", "NAME", "Criteria 1.1");
        when(evidenceJdbcTemplate.queryForList(contains("FROM TBL_FRAME"), eq(5), eq("CTDT"), eq(1)))
                .thenReturn(List.of(f1, f2));

        Map<String, Object> mc1 = Map.of("ID", 100, "F_ID", 20, "ma_mc", "H1.01", "ten_mc", "Doc 1", "path", "/p1", "status", 1, "is_locked", 0);
        when(evidenceJdbcTemplate.queryForList(contains("FROM TBL_MINHCHUNG"), eq(5), eq("CTDT"), eq(1)))
                .thenReturn(List.of(mc1));

        JSONArray tree = new JSONArray();
        JSONArray mcList = new JSONArray();
        service.loop_frame(0, tree, 5, "CTDT", 1, mcList);

        verify(evidenceJdbcTemplate, times(1)).queryForList(contains("FROM TBL_FRAME"), eq(5), eq("CTDT"), eq(1));
        verify(evidenceJdbcTemplate, times(1)).queryForList(contains("FROM TBL_MINHCHUNG"), eq(5), eq("CTDT"), eq(1));

        assertEquals(1, tree.length());
        assertEquals(10, tree.getJSONObject(0).getInt("id"));
        assertEquals(1, tree.getJSONObject(0).getJSONArray("children").length());
        assertEquals(20, tree.getJSONObject(0).getJSONArray("children").getJSONObject(0).getInt("id"));
        assertEquals(1, mcList.length());
        assertEquals("H1.01", mcList.getJSONObject(0).getString("ma_mc"));
    }

    @Test
    void mcExtendFnLoopOrgAllRunsSingleQuery() {
        MCExtend service = new MCExtend();
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", evidenceJdbcTemplate);

        Map<String, Object> f1 = Map.of("ID", 10, "ParentID", 0, "Type", "lv", "F_INDEX", "1", "NAME", "Standard 1");
        Map<String, Object> f2 = Map.of("ID", 20, "ParentID", 10, "Type", "tc", "F_INDEX", "1.1", "NAME", "Criteria 1.1");
        when(evidenceJdbcTemplate.queryForList(contains("FROM TBL_FRAME"), eq(5), eq("CTDT"), eq(1)))
                .thenReturn(List.of(f1, f2));

        JSONArray tree = new JSONArray();
        service.fn_loop_org_all(0, tree, 5, "CTDT", 1);

        verify(evidenceJdbcTemplate, times(1)).queryForList(contains("FROM TBL_FRAME"), eq(5), eq("CTDT"), eq(1));
        assertEquals(1, tree.length());
        assertEquals(20, tree.getJSONObject(0).getJSONArray("children").getJSONObject(0).getInt("id"));
    }

    @Test
    void orgExtendBuildsTreeAndLeavesInSingleQuery() {
        OrgExtend service = new OrgExtend();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        Map<String, Object> root = new HashMap<>();
        root.put("ID", 1);
        root.put("ParentID", 0);
        root.put("OrderID", 1);
        root.put("Code", "PTIT");
        root.put("Name", "University");

        Map<String, Object> leaf1 = new HashMap<>();
        leaf1.put("ID", 2);
        leaf1.put("ParentID", 1);
        leaf1.put("OrderID", 1);
        leaf1.put("Code", "IT");
        leaf1.put("Name", "IT Faculty");

        Map<String, Object> leaf2 = new HashMap<>();
        leaf2.put("ID", 3);
        leaf2.put("ParentID", 1);
        leaf2.put("OrderID", 2);
        leaf2.put("Code", "EE");
        leaf2.put("Name", "EE Faculty");

        when(jdbcTemplate.queryForList(contains("FROM dbo.tbl_org"))).thenReturn(List.of(root, leaf1, leaf2));

        JSONArray tree = new JSONArray();
        JSONArray leaves = new JSONArray();
        service.fn_loop_org_all(0, tree, leaves);

        verify(jdbcTemplate, times(1)).queryForList(contains("FROM dbo.tbl_org"));
        assertEquals(1, tree.length());
        assertFalse(tree.getJSONObject(0).getBoolean("is_leaf"));
        assertEquals(2, tree.getJSONObject(0).getJSONArray("children").length());
        assertEquals(2, leaves.length());
        assertEquals(2, leaves.getJSONObject(0).getInt("id"));
        assertTrue(leaves.getJSONObject(0).getBoolean("is_leaf"));
        assertEquals(3, leaves.getJSONObject(1).getInt("id"));
    }

    @Test
    void sessionServiceFnGetRootOrgHandlesAllEdgeCasesInSingleQuery() {
        SessionService service = new SessionService();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        // Non-positive org_id returns 0 without hitting DB
        assertEquals(0, service.fn_get_root_org(0));
        verifyNoInteractions(jdbcTemplate);

        // Normal root found (ParentID = 0)
        when(jdbcTemplate.queryForList(contains("WITH org_chain AS"), eq(15)))
                .thenReturn(List.of(Map.of("ID", 1, "ParentID", 0, "path", ",15,5,1,")));
        assertEquals(1, service.fn_get_root_org(15));

        // Org does not exist
        when(jdbcTemplate.queryForList(contains("WITH org_chain AS"), eq(999)))
                .thenReturn(Collections.emptyList());
        assertEquals(-1, service.fn_get_root_org(999));

        // Cycle detected (ParentID is already in path)
        when(jdbcTemplate.queryForList(contains("WITH org_chain AS"), eq(10)))
                .thenReturn(List.of(Map.of("ID", 20, "ParentID", 10, "path", ",10,20,")));
        assertEquals(20, service.fn_get_root_org(10));

        // Broken parent link (ParentID > 0 not found in tbl_org and not in path)
        when(jdbcTemplate.queryForList(contains("WITH org_chain AS"), eq(30)))
                .thenReturn(List.of(Map.of("ID", 30, "ParentID", 888, "path", ",30,")));
        assertEquals(-1, service.fn_get_root_org(30));

        verify(jdbcTemplate, times(4)).queryForList(contains("WITH org_chain AS"), anyInt());
    }
}
