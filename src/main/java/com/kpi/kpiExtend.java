package com.kpi;

import java.util.List;
import java.util.Map;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class kpiExtend {

	private static final Logger logger = LoggerFactory.getLogger(kpiExtend.class);

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private com.notification.NotificationExtend notificationExtend;

	/**
	 * On startup, migrate kpi_assignments CHECK constraint on 'role' to allow
	 * both 'A' (department data-entry) and 'B' (approver) roles.
	 */
	@PostConstruct
	public void initKpiSchemaAndTables() {
		// Schema columns and types for kpi_data_points and kpi_value_versions
		// are managed via database migrations, avoiding DDL lock conflicts on startup.
	}

	/**
	 * Save a KPI assignment to the kpi_assignments table
	 * 
	 * @param kpiId The KPI ID to assign
	 * @param departmentId The department ID to assign to
	 * @param role The role associated with the assignment (char(1))
	 * @param assignedBy The user ID who is making the assignment
	 * @return JSONObject with response code and assignment ID
	 */
	@Transactional
	public JSONObject saveAssignment(Integer kpiId, String departmentId, String role, String assignedBy) {
		return saveAssignment(kpiId, departmentId, role, assignedBy, null, true);
	}

	@Transactional
	public JSONObject saveAssignment(Integer kpiId, String departmentId, String role, String assignedBy, boolean sendNotification) {
		return saveAssignment(kpiId, departmentId, role, assignedBy, null, sendNotification);
	}

	@Transactional
	public JSONObject saveAssignment(Integer kpiId, String departmentId, String role, String assignedBy, String assignedTo, boolean sendNotification) {
		return saveAssignment(kpiId, departmentId, role, assignedBy, assignedTo, sendNotification, null, null, null);
	}

	@Transactional
	public JSONObject saveAssignment(Integer kpiId, String departmentId, String role, String assignedBy, String assignedTo, boolean sendNotification, String updateMode, String sourceSystem, String syncFrequency) {
		invalidateKpisWithAssignmentsCache();
		JSONObject response = new JSONObject();
		try {
			if (kpiId == null || kpiId <= 0) {
				response.put("code", 400);
				response.put("description", "KPI ID is required and must be greater than 0");
				return response;
			}
			if (role == null || role.isEmpty()) {
				response.put("code", 400);
				response.put("description", "Role is required");
				return response;
			}

			String normalizedDeptId = (departmentId == null || departmentId.trim().isEmpty() || "null".equalsIgnoreCase(departmentId.trim()))
					? null
					: departmentId.trim();

			// --- Role C (Employee data entry assignment) routing ---
			if ("C".equalsIgnoreCase(role) || "EMPLOYEE".equalsIgnoreCase(role) || "ASSIGNEE".equalsIgnoreCase(role)) {
				Integer deptAssignmentId = null;
				try {
					if (normalizedDeptId != null) {
						deptAssignmentId = jdbcTemplate.queryForObject(
							"SELECT TOP 1 assignment_id FROM kpi_assignments WHERE kpi_id = ? AND role = 'A' AND department_id = ?",
							Integer.class, kpiId, normalizedDeptId
						);
					} else {
						deptAssignmentId = jdbcTemplate.queryForObject(
							"SELECT TOP 1 assignment_id FROM kpi_assignments WHERE kpi_id = ? AND role = 'A' ORDER BY assignment_id DESC",
							Integer.class, kpiId
						);
					}
				} catch (Exception ex) {
					// Create role A assignment if not yet present for this department
					if (normalizedDeptId != null) {
						JSONObject aRes = saveAssignment(kpiId, normalizedDeptId, "A", assignedBy, null, false, null, null, null);
						if (aRes.has("assignment_id")) {
							deptAssignmentId = aRes.getInt("assignment_id");
						}
					}
				}

				// Allow explicit empty string to clear specialist assignment; only fall back to assignedBy when assignedTo is null
				String targetEmployee;
				if (assignedTo == null) {
					targetEmployee = assignedBy;
				} else if ("null".equalsIgnoreCase(assignedTo.trim())) {
					targetEmployee = "";
				} else {
					targetEmployee = assignedTo.trim();
				}

				if (deptAssignmentId != null && deptAssignmentId > 0) {
					return saveEmployeeAssignment(deptAssignmentId, targetEmployee, assignedBy, true, false);
				} else {
					response.put("code", 200);
					response.put("description", "Thành công");
					return response;
				}
			}

			if (assignedBy == null || assignedBy.trim().isEmpty() || "null".equalsIgnoreCase(assignedBy.trim())) {
				if ("B".equalsIgnoreCase(role)) {
					// Delete Role B assignment when cleared/unselected
					String deleteSql = "DELETE FROM kpi_assignments WHERE kpi_id = ? AND role = 'B'";
					jdbcTemplate.update(deleteSql, kpiId);
					response.put("code", 200);
					response.put("description", "Thành công (Đã xóa người phê duyệt)");
					return response;
				}
				if ("A".equalsIgnoreCase(role)) {
					assignedBy = "1";
				} else {
					response.put("code", 400);
					response.put("description", "Assigned By user ID is required");
					return response;
				}
			}

			// Resolve KPI code & fixed backend schedule (Role A governance vs system wiring)
			String kpiCode = null;
			KpiSyncScheduleInfo fixedSched = null;
			boolean isRoleA = "A".equalsIgnoreCase(role);
			if (isRoleA) {
				try {
					kpiCode = jdbcTemplate.queryForObject(
						"SELECT TOP 1 kpi_code FROM kpi_definitions WHERE kpi_id = ?",
						String.class, kpiId
					);
				} catch (Exception ignored) {
					kpiCode = null;
				}
				fixedSched = getKpiSyncScheduleInfo(kpiCode);
			}

			boolean hasExplicitSyncMode = isRoleA && (fixedSched != null || (updateMode != null && !updateMode.trim().isEmpty()));
			String effUpdateMode = "MANUAL";
			String effSourceSystem = null;
			String effSyncFrequency = null;

			if (fixedSched != null) {
				// Rule #1: 17 backend-scheduled KPIs keep their wired system locked while governing department stays editable
				effUpdateMode = "AUTOMATED";
				effSourceSystem = fixedSched.sourceSystem;
				effSyncFrequency = fixedSched.frequency;
			} else if (updateMode != null && !updateMode.trim().isEmpty()) {
				if ("AUTOMATED".equalsIgnoreCase(updateMode.trim())) {
					effUpdateMode = "AUTOMATED";
					effSourceSystem = (sourceSystem != null && !sourceSystem.trim().isEmpty() && !"null".equalsIgnoreCase(sourceSystem.trim()))
							? sourceSystem.trim() : null;
					effSyncFrequency = (syncFrequency != null && !syncFrequency.trim().isEmpty() && !"null".equalsIgnoreCase(syncFrequency.trim()))
							? syncFrequency.trim() : "MONTHLY";
				} else {
					effUpdateMode = "MANUAL";
					effSourceSystem = null;
					effSyncFrequency = null;
				}
			}

			// Check if KPI assignment already exists for the given kpiId and role
			String checkSql = "SELECT COUNT(*) FROM kpi_assignments WHERE kpi_id = ? AND role = ?";
			Integer count = jdbcTemplate.queryForObject(checkSql, Integer.class, kpiId, role);

			if (count != null && count > 0) {
				// Update existing assignment for this kpi_id & role
				int rowsAffected;
				if (hasExplicitSyncMode) {
					try {
						if ("AUTOMATED".equals(effUpdateMode)) {
							// Keep existing last_synced_at, sync_status, allow_manual_override intact
							String updateSql = "UPDATE kpi_assignments SET department_id = ?, assigned_date = GETDATE(), assigned_by = ?, update_mode = ?, source_system = ?, sync_frequency = ? WHERE kpi_id = ? AND role = ?";
							rowsAffected = jdbcTemplate.update(updateSql, normalizedDeptId, assignedBy, effUpdateMode, effSourceSystem, effSyncFrequency, kpiId, role);
						} else {
							String updateSql = "UPDATE kpi_assignments SET department_id = ?, assigned_date = GETDATE(), assigned_by = ?, update_mode = ?, source_system = NULL, sync_frequency = NULL, sync_status = NULL WHERE kpi_id = ? AND role = ?";
							rowsAffected = jdbcTemplate.update(updateSql, normalizedDeptId, assignedBy, effUpdateMode, kpiId, role);
						}
					} catch (Exception exSyncCol) {
						logger.warn("Fallback update without sync columns for kpiId=" + kpiId + ": " + exSyncCol.getMessage());
						String updateSql = "UPDATE kpi_assignments SET department_id = ?, assigned_date = GETDATE(), assigned_by = ? WHERE kpi_id = ? AND role = ?";
						rowsAffected = jdbcTemplate.update(updateSql, normalizedDeptId, assignedBy, kpiId, role);
					}
				} else {
					// Preserve existing update_mode/source_system/sync_frequency when caller doesn't specify them
					String updateSql = "UPDATE kpi_assignments SET department_id = ?, assigned_date = GETDATE(), assigned_by = ? WHERE kpi_id = ? AND role = ?";
					rowsAffected = jdbcTemplate.update(updateSql, normalizedDeptId, assignedBy, kpiId, role);
				}

				if (rowsAffected > 0) {
					String selectSql = "SELECT TOP 1 assignment_id FROM kpi_assignments WHERE kpi_id = ? AND role = ? ORDER BY assignment_id DESC";
					Integer assignmentId = jdbcTemplate.queryForObject(selectSql, Integer.class, kpiId, role);

					response.put("code", 200);
					response.put("description", "Thành công");
					response.put("assignment_id", assignmentId);

					if (sendNotification) {
						dispatchSingleAssignmentNotification(kpiId, normalizedDeptId, role, assignedBy);
					}
				} else {
					response.put("code", 500);
					response.put("description", "Failed to update assignment");
				}
			} else {
				// Insert into kpi_assignments table
				org.springframework.jdbc.support.KeyHolder keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
				final String finalAssignedBy = assignedBy;
				final String finalDeptId = normalizedDeptId;
				final String finalUpdateMode = effUpdateMode;
				final String finalSourceSystem = effSourceSystem;
				final String finalSyncFrequency = effSyncFrequency;
				final String finalSyncStatus = "AUTOMATED".equals(effUpdateMode) ? "PENDING" : null;
				int rowsAffected;
				if (isRoleA) {
					try {
						String insertWithSyncSql = "INSERT INTO kpi_assignments (kpi_id, department_id, role, assigned_date, assigned_by, update_mode, source_system, sync_frequency, sync_status, allow_manual_override) "
								+ "VALUES (?, ?, ?, GETDATE(), ?, ?, ?, ?, ?, 1)";
						rowsAffected = jdbcTemplate.update(con -> {
							PreparedStatement ps = con.prepareStatement(insertWithSyncSql, java.sql.Statement.RETURN_GENERATED_KEYS);
							ps.setInt(1, kpiId);
							if (finalDeptId == null) {
								ps.setNull(2, java.sql.Types.VARCHAR);
							} else {
								ps.setString(2, finalDeptId);
							}
							ps.setString(3, role);
							ps.setString(4, finalAssignedBy);
							ps.setString(5, finalUpdateMode);
							if (finalSourceSystem == null) {
								ps.setNull(6, java.sql.Types.VARCHAR);
							} else {
								ps.setString(6, finalSourceSystem);
							}
							if (finalSyncFrequency == null) {
								ps.setNull(7, java.sql.Types.VARCHAR);
							} else {
								ps.setString(7, finalSyncFrequency);
							}
							if (finalSyncStatus == null) {
								ps.setNull(8, java.sql.Types.VARCHAR);
							} else {
								ps.setString(8, finalSyncStatus);
							}
							return ps;
						}, keyHolder);
					} catch (Exception exSyncCol) {
						logger.warn("Fallback insert without sync columns for kpiId=" + kpiId + ": " + exSyncCol.getMessage());
						String sql = "INSERT INTO kpi_assignments (kpi_id, department_id, role, assigned_date, assigned_by) "
								+ "VALUES (?, ?, ?, GETDATE(), ?)";
						rowsAffected = jdbcTemplate.update(con -> {
							PreparedStatement ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
							ps.setInt(1, kpiId);
							if (finalDeptId == null) {
								ps.setNull(2, java.sql.Types.VARCHAR);
							} else {
								ps.setString(2, finalDeptId);
							}
							ps.setString(3, role);
							ps.setString(4, finalAssignedBy);
							return ps;
						}, keyHolder);
					}
				} else {
					String sql = "INSERT INTO kpi_assignments (kpi_id, department_id, role, assigned_date, assigned_by) "
							+ "VALUES (?, ?, ?, GETDATE(), ?)";
					rowsAffected = jdbcTemplate.update(con -> {
						PreparedStatement ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
						ps.setInt(1, kpiId);
						if (finalDeptId == null) {
							ps.setNull(2, java.sql.Types.VARCHAR);
						} else {
							ps.setString(2, finalDeptId);
						}
						ps.setString(3, role);
						ps.setString(4, finalAssignedBy);
						return ps;
					}, keyHolder);
				}

				if (rowsAffected > 0) {
					Integer assignmentId = keyHolder.getKey() != null ? keyHolder.getKey().intValue() : null;

					response.put("code", 200);
					response.put("description", "Thành công");
					response.put("assignment_id", assignmentId);

					if (sendNotification) {
						dispatchSingleAssignmentNotification(kpiId, normalizedDeptId, role, assignedBy);
					}
				} else {
					response.put("code", 500);
					response.put("description", "Failed to insert assignment");
				}
			}
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	private void dispatchSingleAssignmentNotification(Integer kpiId, String departmentId, String role, String assignedBy) {
		if (notificationExtend == null) return;
		try {
			String kpiCode = jdbcTemplate.queryForObject("SELECT kpi_code FROM kpi_definitions WHERE kpi_id = ?", String.class, kpiId);
			String codeStr = (kpiCode != null ? kpiCode : String.valueOf(kpiId));
			if ("B".equalsIgnoreCase(role)) {
				if (assignedBy != null && !assignedBy.isBlank()) {
					notificationExtend.dispatchNotification(
						"KPI_ASSIGNED",
						"KPI",
						"info",
						"Phân công phê duyệt chỉ số KPI: " + codeStr,
						"Bạn đã được phân công phê duyệt chỉ số KPI '" + codeStr + "'.",
						null,
						departmentId,
						"KPI_ASSIGNMENT",
						String.valueOf(kpiId),
						"/kpi?code=" + codeStr,
						"SYSTEM",
						java.util.Collections.singletonList(assignedBy)
					);
				}
			} else {
				if (departmentId != null && !departmentId.isBlank()) {
					notificationExtend.dispatchNotification(
						"KPI_ASSIGNED",
						"KPI",
						"info",
						"Phân công chỉ số KPI: " + codeStr,
						"Đơn vị đã được phân công thực hiện/nhập liệu chỉ số KPI '" + codeStr + "'.",
						"TRUONG_DON_VI",
						departmentId,
						"KPI_ASSIGNMENT",
						String.valueOf(kpiId),
						"/kpi?code=" + codeStr,
						assignedBy != null ? assignedBy : "SYSTEM",
						null
					);
				}
			}
		} catch (Exception notifEx) {
			logger.warn("Error dispatching KPI_ASSIGNED notification: " + notifEx.getMessage());
		}
	}

	/**
	 * Get list of all KPI definitions (excluding deleted ones)
	 * 
	 * @return JSONArray containing all KPI definitions
	 */
	public JSONArray getKpiDefinitions() {
		JSONArray jsaDefinitions = new JSONArray();
		try {
			// Query KPI definitions from database using exact column names
			String sql = "SELECT k.kpi_id, k.kpi_code, k.name, k.category, k.unit, k.measurement, k.source, k.cycle, k.target, k.target_rationale, k.description " +
					"FROM kpi_definitions k " +
					"WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
					"ORDER BY k.kpi_code ASC, k.kpi_id ASC";
			
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
			for (Map<String, Object> row : rows) {
				JSONObject joKpi = new JSONObject();
				joKpi.put("kpi_id", row.get("kpi_id"));
				joKpi.put("kpi_code", row.get("kpi_code"));
				joKpi.put("kpi_name", row.get("name") != null ? row.get("name") : row.get("kpi_code"));
				joKpi.put("name", row.get("name"));
				joKpi.put("category", row.get("category"));
				joKpi.put("category_code", row.get("category"));
				joKpi.put("unit", row.get("unit"));
				joKpi.put("measurement", row.get("measurement"));
				joKpi.put("formula", row.get("measurement"));
				joKpi.put("source", row.get("source"));
				joKpi.put("data_source", row.get("source"));
				joKpi.put("cycle", row.get("cycle"));
				joKpi.put("target", row.get("target"));
				joKpi.put("target_rationale", row.get("target_rationale") != null ? row.get("target_rationale") : "");
				joKpi.put("description", row.get("description"));
				jsaDefinitions.put(joKpi);
			}
		} catch (Exception e) {
			System.err.println("Error fetching kpi_definitions: " + e.getMessage());
			e.printStackTrace();
		}
		return jsaDefinitions;
	}

	/**
	 * Get KPI definition by ID (excluding deleted ones)
	 * 
	 * @param kpiId The ID of the KPI
	 * @return JSONObject containing KPI definition or empty if not found or deleted
	 */
	public JSONObject getKpiDefinitionById(Integer kpiId) {
		JSONObject joKpi = new JSONObject();
		try {
			String sql = "SELECT k.kpi_id, k.kpi_code, k.name as kpi_name, " +
					"k.category, k.unit, k.measurement, k.source, k.cycle, k.target, k.target_rationale, ISNULL(m.weight, 1.0) as weight " +
					"FROM kpi_definitions k " +
					"LEFT JOIN vertex_members m ON k.kpi_id = m.kpi_id " +
					"WHERE kpi_id = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL)";
			
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, kpiId);
			if (!rows.isEmpty()) {
				Map<String, Object> row = rows.get(0);
				joKpi.put("kpi_id", row.get("kpi_id"));
				joKpi.put("kpi_code", row.get("kpi_code"));
				joKpi.put("kpi_name", row.get("kpi_name"));
				joKpi.put("category", row.get("category"));
				joKpi.put("unit", row.get("unit"));
				joKpi.put("measurement", row.get("measurement"));
				joKpi.put("source", row.get("source"));
				joKpi.put("cycle", row.get("cycle"));
				joKpi.put("target", row.get("target"));
				joKpi.put("target_rationale", row.get("target_rationale") != null ? row.get("target_rationale") : "");
				joKpi.put("weight", row.get("weight") != null ? ((Number) row.get("weight")).doubleValue() : 1.0);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return joKpi;
	}

	/**
	 * Get KPI definitions by category (excluding deleted ones)
	 * 
	 * @param category The category to filter by
	 * @return JSONArray containing KPI definitions for the category
	 */
	public JSONArray getKpiDefinitionsByCategory(String category) {
		JSONArray jsaDefinitions = new JSONArray();
		try {
			String sql = "SELECT k.kpi_id, k.kpi_code, k.name as kpi_name, " +
					"k.category, k.unit, k.measurement, k.source, k.cycle, k.target, k.target_rationale, ISNULL(m.weight, 1.0) as weight " +
					"FROM kpi_definitions k " +
					"LEFT JOIN vertex_members m ON k.kpi_id = m.kpi_id " +
					"WHERE k.category = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
					"ORDER BY k.kpi_id ASC";
			
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, category);
			for (Map<String, Object> row : rows) {
				JSONObject joKpi = new JSONObject();
				joKpi.put("kpi_id", row.get("kpi_id"));
				joKpi.put("kpi_code", row.get("kpi_code"));
				joKpi.put("kpi_name", row.get("kpi_name"));
				joKpi.put("category", row.get("category"));
				joKpi.put("unit", row.get("unit"));
				joKpi.put("measurement", row.get("measurement"));
				joKpi.put("source", row.get("source"));
				joKpi.put("cycle", row.get("cycle"));
				joKpi.put("target", row.get("target"));
				joKpi.put("target_rationale", row.get("target_rationale") != null ? row.get("target_rationale") : "");
				joKpi.put("weight", row.get("weight") != null ? ((Number) row.get("weight")).doubleValue() : 1.0);
				jsaDefinitions.put(joKpi);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return jsaDefinitions;
	}

	/**
	 * Add a new KPI definition to the kpi_definitions table
	 * 
	 * @param code KPI code (e.g., T1.01)
	 * @param name KPI name/description
	 * @param category KPI category
	 * @param unit Unit of measurement
	 * @param measurement Calculation formula
	 * @param source Source of data collection
	 * @param cycle Reporting frequency
	 * @param target KPI target
	 * @return JSONObject with response code and KPI ID
	 */
	@Transactional
	public JSONObject addKpiDefinition(String code, String name, String category, String unit, 
										String measurement, String source, String cycle, String target, String targetRationale) {
		JSONObject response = new JSONObject();
		try {
			// Validate inputs
			if (code == null || code.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "KPI code is required");
				return response;
			}
			if (name == null || name.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "KPI name is required");
				return response;
			}
			if (category == null || category.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "Category is required");
				return response;
			}
			if (unit == null || unit.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "Unit is required");
				return response;
			}
			if (measurement == null || measurement.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "Formula is required");
				return response;
			}
			if (source == null || source.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "Data source is required");
				return response;
			}
			if (cycle == null || cycle.trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "Frequency is required");
				return response;
			}

			// Check if code already exists
			String checkSql = "SELECT COUNT(*) as cnt FROM kpi_definitions WHERE kpi_code = ?";
			Integer count = jdbcTemplate.queryForObject(checkSql, new Object[]{code}, Integer.class);
			if (count != null && count > 0) {
				response.put("code", 409);
				response.put("description", "KPI code already exists");
				return response;
			}

			// Insert into kpi_definitions table
			String sql = "INSERT INTO kpi_definitions (kpi_code, name, category, unit, measurement, source, cycle, target, target_rationale) "
					+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
			
			org.springframework.jdbc.support.KeyHolder keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
			int rowsAffected = jdbcTemplate.update(con -> {
				PreparedStatement ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
				ps.setObject(1, code);
				ps.setObject(2, name);
				ps.setObject(3, category);
				ps.setObject(4, unit);
				ps.setObject(5, measurement);
				ps.setObject(6, source);
				ps.setObject(7, cycle);
				ps.setObject(8, target);
				ps.setObject(9, targetRationale);
				return ps;
			}, keyHolder);
			
			if (rowsAffected > 0) {
				Integer kpiId = keyHolder.getKey() != null ? keyHolder.getKey().intValue() : null;
				
				response.put("code", 201);
				response.put("description", "Thành công");
				response.put("kpi_id", kpiId);
				response.put("kpi_code", code);

				invalidateKpisWithAssignmentsCache();
				recalculateVertexValues(kpiId, code, category);

				try {
					if (notificationExtend != null) {
						notificationExtend.dispatchNotification(
							"KPI_CREATED",
							"KPI",
							"info",
							"Khởi tạo chỉ số KPI mới: " + code,
							"Chỉ số KPI '" + name + "' (Mã: " + code + ", Loại: " + category + ") đã được khởi tạo thành công.",
							"ALL",
							null,
							"KPI_DEFINITION",
							code,
							"/kpi?code=" + code,
							"SYSTEM",
							null
						);
					}
				} catch (Exception notifEx) {
					logger.error("Error dispatching KPI_CREATED notification: " + notifEx.getMessage());
				}
			} else {
				response.put("code", 500);
				response.put("description", "Failed to insert KPI definition");
			}
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}
	
	
	/**
	 * Initialize kpi_definition_logs table if not exists.
	 */
	public void initKpiDefinitionLogsTable() {
		try {
			String sql = 
				"IF NOT EXISTS (SELECT * FROM sys.tables WHERE name = 'kpi_definition_logs') " +
				"BEGIN " +
				"    CREATE TABLE kpi_definition_logs ( " +
				"        log_id INT IDENTITY(1,1) PRIMARY KEY, " +
				"        kpi_id INT NOT NULL, " +
				"        kpi_code NVARCHAR(50), " +
				"        field_name NVARCHAR(100), " +
				"        field_label NVARCHAR(100), " +
				"        old_value NVARCHAR(MAX), " +
				"        new_value NVARCHAR(MAX), " +
				"        modified_by NVARCHAR(100), " +
				"        modified_at DATETIME DEFAULT GETDATE() " +
				"    ); " +
				"END " +
				"ELSE BEGIN " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'field_label') " +
				"        ALTER TABLE kpi_definition_logs ADD field_label NVARCHAR(100) NULL; " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'kpi_code') " +
				"        ALTER TABLE kpi_definition_logs ADD kpi_code NVARCHAR(50) NULL; " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'field_name') " +
				"        ALTER TABLE kpi_definition_logs ADD field_name NVARCHAR(100) NULL; " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'old_value') " +
				"        ALTER TABLE kpi_definition_logs ADD old_value NVARCHAR(MAX) NULL; " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'new_value') " +
				"        ALTER TABLE kpi_definition_logs ADD new_value NVARCHAR(MAX) NULL; " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'modified_by') " +
				"        ALTER TABLE kpi_definition_logs ADD modified_by NVARCHAR(100) NULL; " +
				"    IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_definition_logs') AND name = 'modified_at') " +
				"        ALTER TABLE kpi_definition_logs ADD modified_at DATETIME DEFAULT GETDATE(); " +
				"END";
			jdbcTemplate.execute(sql);
		} catch (Exception e) {
			System.err.println("Error initializing kpi_definition_logs table: " + e.getMessage());
		}
	}

	public JSONObject addKpiDefinition(String code, String name, String category, String unit, 
										String measurement, String source, String cycle, String target) {
		return addKpiDefinition(code, name, category, unit, measurement, source, cycle, target, null);
	}

	@Transactional
	public JSONObject editKpiDefinition(int kpiId, String code, String name, String category, String unit, 
										String formula, String dataSource, String frequency, String target, String targetRationale, String description, String modifiedBy) {
		JSONObject response = new JSONObject();
		try {
			initKpiDefinitionLogsTable();

			// Validate kpi_id
			if (kpiId <= 0) {
				response.put("code", 400);
				response.put("description", "KPI ID không hợp lệ.");
				return response;
			}

			// Fetch existing KPI definition
			List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
				"SELECT kpi_id, kpi_code, name, category, unit, measurement, source, description, target, target_rationale " +
				"FROM kpi_definitions WHERE kpi_id = ?", kpiId
			);

			if (existingRows.isEmpty()) {
				response.put("code", 404);
				response.put("description", "Không tìm thấy định nghĩa KPI.");
				return response;
			}

			Map<String, Object> oldData = existingRows.get(0);
			String currentKpiCode = oldData.get("kpi_code") != null ? oldData.get("kpi_code").toString() : (code != null ? code : "");

			// If code is being changed, verify it doesn't conflict with another KPI
			if (code != null && !code.trim().isEmpty() && !code.trim().equalsIgnoreCase(currentKpiCode)) {
				Integer count = jdbcTemplate.queryForObject(
					"SELECT COUNT(*) FROM kpi_definitions WHERE kpi_code = ? AND kpi_id <> ?",
					Integer.class, code.trim(), kpiId
				);
				if (count != null && count > 0) {
					response.put("code", 409);
					response.put("description", "Mã KPI đã tồn tại trên hệ thống.");
					return response;
				}
			}

			String updater = (modifiedBy != null && !modifiedBy.isBlank()) ? modifiedBy.trim() : "Admin";

			// Build UPDATE query and track changed fields
			StringBuilder sql = new StringBuilder("UPDATE kpi_definitions SET ");
			List<Object> parameters = new ArrayList<>();
			List<Map<String, String>> changeLogs = new ArrayList<>();

			// 1. KPI Name (name)
			if (name != null) {
				String oldVal = oldData.get("name") != null ? oldData.get("name").toString().trim() : "";
				String newVal = name.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("name = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "name");
					logItem.put("field_label", "Tên chỉ số KPI");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 2. Formula / Measurement (measurement)
			if (formula != null) {
				String oldVal = oldData.get("measurement") != null ? oldData.get("measurement").toString().trim() : "";
				String newVal = formula.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("measurement = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "measurement");
					logItem.put("field_label", "Công thức tính toán");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 3. Data Source (source)
			if (dataSource != null) {
				String oldVal = oldData.get("source") != null ? oldData.get("source").toString().trim() : "";
				String newVal = dataSource.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("source = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "source");
					logItem.put("field_label", "Nguồn dữ liệu");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 4. Unit (unit)
			if (unit != null) {
				String oldVal = oldData.get("unit") != null ? oldData.get("unit").toString().trim() : "";
				String newVal = unit.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("unit = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "unit");
					logItem.put("field_label", "Đơn vị tính");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 5. Target (target)
			if (target != null) {
				String oldVal = oldData.get("target") != null ? oldData.get("target").toString().trim() : "";
				String newVal = target.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("target = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "target");
					logItem.put("field_label", "Mục tiêu chỉ số");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 5b. Target Rationale (target_rationale)
			if (targetRationale != null) {
				String oldVal = oldData.get("target_rationale") != null ? oldData.get("target_rationale").toString().trim() : "";
				String newVal = targetRationale.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("target_rationale = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "target_rationale");
					logItem.put("field_label", "Căn cứ xác định mục tiêu");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 6. Description (description)
			if (description != null) {
				String oldVal = oldData.get("description") != null ? oldData.get("description").toString().trim() : "";
				String newVal = description.trim();
				if (!oldVal.equals(newVal)) {
					sql.append("description = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "description");
					logItem.put("field_label", "Mô tả chỉ số");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 7. KPI Code (kpi_code)
			if (code != null && !code.trim().isEmpty()) {
				String oldVal = oldData.get("kpi_code") != null ? oldData.get("kpi_code").toString().trim() : "";
				String newVal = code.trim();
				if (!oldVal.equalsIgnoreCase(newVal)) {
					sql.append("kpi_code = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "kpi_code");
					logItem.put("field_label", "Mã KPI");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 8. Reporting Cycle (cycle)
			if (frequency != null && !frequency.trim().isEmpty()) {
				String oldVal = oldData.get("cycle") != null ? oldData.get("cycle").toString().trim() : "";
				String newVal = frequency.trim();
				if (!oldVal.equalsIgnoreCase(newVal)) {
					sql.append("cycle = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "cycle");
					logItem.put("field_label", "Chu kỳ báo cáo");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// 9. Category (category)
			if (category != null && !category.trim().isEmpty()) {
				String oldVal = oldData.get("category") != null ? oldData.get("category").toString().trim() : "";
				String newVal = category.trim();
				if (!oldVal.equalsIgnoreCase(newVal)) {
					sql.append("category = ?, ");
					parameters.add(newVal);
					Map<String, String> logItem = new HashMap<>();
					logItem.put("field_name", "category");
					logItem.put("field_label", "Danh mục KPI");
					logItem.put("old_value", oldVal);
					logItem.put("new_value", newVal);
					changeLogs.add(logItem);
				}
			}

			// If no fields changed, return success with notice
			if (changeLogs.isEmpty()) {
				response.put("code", 200);
				response.put("description", "Không có thay đổi nào được thực hiện.");
				return response;
			}

			// Trim trailing comma and space
			sql.setLength(sql.length() - 2);
			sql.append(" WHERE kpi_id = ?");
			parameters.add(kpiId);

			int rowsAffected = jdbcTemplate.update(sql.toString(), parameters.toArray());
			if (rowsAffected > 0) {
				// Insert change log records into kpi_definition_logs
				String logSql = 
					"INSERT INTO kpi_definition_logs (kpi_id, kpi_code, field_name, field_label, old_value, new_value, modified_by, modified_at) " +
					"VALUES (?, ?, ?, ?, ?, ?, ?, GETDATE())";

				for (Map<String, String> logItem : changeLogs) {
					jdbcTemplate.update(
						logSql,
						kpiId,
						currentKpiCode,
						logItem.get("field_name"),
						logItem.get("field_label"),
						logItem.get("old_value"),
						logItem.get("new_value"),
						updater
					);
				}

				invalidateKpisWithAssignmentsCache();

				// Recalculate vertex values when KPI definition/target is updated
				String categoryForVertex = category != null ? category : (oldData.get("category") != null ? oldData.get("category").toString() : null);
				JSONObject recalculatedVertices = recalculateVertexValues(kpiId, currentKpiCode, categoryForVertex);
				if (recalculatedVertices != null) {
					response.put("recalculated_vertices", recalculatedVertices);
				}

				response.put("code", 200);
				response.put("description", "Cập nhật định nghĩa KPI, tính toán lại các đỉnh chiều (Vertices) và ghi lịch sử thay đổi thành công.");
				response.put("changed_fields_count", changeLogs.size());

				try {
					if (notificationExtend != null) {
						notificationExtend.dispatchNotification(
							"KPI_UPDATED",
							"KPI",
							"info",
							"Cập nhật định nghĩa KPI: " + currentKpiCode,
							"Thông tin chỉ số KPI '" + currentKpiCode + "' vừa được cập nhật (" + changeLogs.size() + " mục thay đổi bởi " + updater + ").",
							"ALL",
							null,
							"KPI_DEFINITION",
							currentKpiCode,
							"/kpi?code=" + currentKpiCode,
							updater,
							null
						);
					}
				} catch (Exception notifEx) {
					logger.error("Error dispatching KPI_UPDATED notification: " + notifEx.getMessage());
				}
			} else {
				response.put("code", 500);
				response.put("description", "Lỗi cập nhật định nghĩa KPI vào cơ sở dữ liệu.");
			}
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	public JSONObject editKpiDefinition(int kpiId, String code, String name, String category, String unit, 
										String formula, String dataSource, String frequency, String target, String description, String modifiedBy) {
		return editKpiDefinition(kpiId, code, name, category, unit, formula, dataSource, frequency, target, null, description, modifiedBy);
	}

	public JSONObject editKpiDefinition(int kpiId, String code, String name, String category, String unit, 
										String formula, String dataSource, String frequency) {
		return editKpiDefinition(kpiId, code, name, category, unit, formula, dataSource, frequency, null, null, null, "Admin");
	}

	public JSONArray getKpiDefinitionHistory(int kpiId) {
		return getKpiDefinitionHistory(kpiId, null);
	}

	/**
	 * Get history of changes for a specific KPI definition, supporting ID, Code, or both.
	 */
	public JSONArray getKpiDefinitionHistory(int kpiId, String kpiCode) {
		initKpiDefinitionLogsTable();
		JSONArray historyList = new JSONArray();
		try {
			String sql = 
				"SELECT log_id, kpi_id, kpi_code, field_name, field_label, old_value, new_value, modified_by, modified_at " +
				"FROM kpi_definition_logs ";
			
			List<Object> params = new ArrayList<>();
			if (kpiId > 0 && kpiCode != null && !kpiCode.trim().isEmpty()) {
				sql += "WHERE (kpi_id = ? OR kpi_code = ?) ";
				params.add(kpiId);
				params.add(kpiCode.trim());
			} else if (kpiId > 0) {
				sql += "WHERE kpi_id = ? ";
				params.add(kpiId);
			} else if (kpiCode != null && !kpiCode.trim().isEmpty()) {
				sql += "WHERE kpi_code = ? ";
				params.add(kpiCode.trim());
			}
			sql += "ORDER BY modified_at DESC, log_id DESC";

			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, params.toArray());
			for (Map<String, Object> row : rows) {
				JSONObject item = new JSONObject();
				item.put("log_id", row.get("log_id"));
				item.put("kpi_id", row.get("kpi_id"));
				item.put("kpi_code", row.get("kpi_code"));
				item.put("field_name", row.get("field_name"));
				item.put("field_label", row.get("field_label") != null ? row.get("field_label") : row.get("field_name"));
				item.put("old_value", row.get("old_value") != null ? row.get("old_value") : "");
				item.put("new_value", row.get("new_value") != null ? row.get("new_value") : "");
				item.put("modified_by", row.get("modified_by") != null ? row.get("modified_by") : "Admin");
				item.put("modified_at", row.get("modified_at") != null ? row.get("modified_at").toString() : "");
				historyList.put(item);
			}
		} catch (Exception e) {
			System.err.println("Error fetching KPI definition history: " + e.getMessage());
		}
		return historyList;
	}


	/**
	 * Soft-delete a KPI definition by marking it as deleted
	 * 
	 * @param kpiId The ID of the KPI to delete
	 * @return JSONObject with response code
	 */
	@Transactional
	public JSONObject deleteKpiDefinition(Integer kpiId) {
		invalidateKpisWithAssignmentsCache();
		JSONObject response = new JSONObject();
		try {
			// Validate input
			if (kpiId == null || kpiId <= 0) {
				response.put("code", 400);
				response.put("description", "KPI ID is required and must be greater than 0");
				return response;
			}

			// Check if KPI exists and is not already deleted
			String checkSql = "SELECT COUNT(*) as cnt FROM kpi_definitions WHERE kpi_id = ? AND (is_deleted = 0 OR is_deleted IS NULL)";
			Integer count = jdbcTemplate.queryForObject(checkSql, new Object[]{kpiId}, Integer.class);
			if (count == null || count == 0) {
				response.put("code", 404);
				response.put("description", "KPI not found or already deleted");
				return response;
			}

			// Soft-delete the KPI by setting is_deleted = 1
			String sql = "UPDATE kpi_definitions SET is_deleted = 1 WHERE kpi_id = ?";
			int rowsAffected = jdbcTemplate.update(sql, kpiId);

			if (rowsAffected > 0) {
				response.put("code", 200);
				response.put("description", "Thành công");
				response.put("kpi_id", kpiId);

				try {
					if (notificationExtend != null) {
						String kpiCode = jdbcTemplate.queryForObject("SELECT kpi_code FROM kpi_definitions WHERE kpi_id = ?", String.class, kpiId);
						notificationExtend.dispatchNotification(
							"KPI_DELETED",
							"KPI",
							"warning",
							"Hủy chỉ số KPI: " + (kpiCode != null ? kpiCode : kpiId),
							"Chỉ số KPI '" + (kpiCode != null ? kpiCode : kpiId) + "' đã được rút/xóa khỏi hệ thống.",
							"ADMIN",
							null,
							"KPI_DEFINITION",
							String.valueOf(kpiId),
							"/kpi",
							"SYSTEM",
							null
						);
					}
				} catch (Exception notifEx) {
					logger.error("Error dispatching KPI_DELETED notification: " + notifEx.getMessage());
				}
			} else {
				response.put("code", 500);
				response.put("description", "Failed to delete KPI");
			}
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	/**
	 * Initialize kpi_employee_assignments table if not exists.
	 */
	private static volatile boolean employeeAssignmentsTableInitialized = false;

	public void initKpiEmployeeAssignmentsTable() {
		if (employeeAssignmentsTableInitialized) return;
		try {
			String sql = 
				"IF NOT EXISTS (SELECT * FROM sys.tables WHERE name = 'kpi_employee_assignments') " +
				"BEGIN " +
				"    CREATE TABLE kpi_employee_assignments ( " +
				"        employee_assignment_id INT IDENTITY(1,1) PRIMARY KEY, " +
				"        assignment_id INT NOT NULL, " +
				"        employee_id VARCHAR(100) NOT NULL, " +
				"        assigned_date DATETIME DEFAULT GETDATE(), " +
				"        assigned_by VARCHAR(100) NULL, " +
				"        allow_manual_override BIT NOT NULL DEFAULT 1, " +
				"        is_overridden BIT NOT NULL DEFAULT 0, " +
				"        CONSTRAINT fk_assignment FOREIGN KEY (assignment_id) REFERENCES kpi_assignments(assignment_id) ON DELETE CASCADE " +
				"    ); " +
				"END " +
				"IF EXISTS (SELECT 1 FROM sys.columns c JOIN sys.types t ON c.user_type_id = t.user_type_id WHERE c.object_id = OBJECT_ID('kpi_employee_assignments') AND c.name = 'employee_id' AND t.name NOT IN ('varchar', 'nvarchar')) " +
				"BEGIN " +
				"    ALTER TABLE kpi_employee_assignments ALTER COLUMN employee_id VARCHAR(100) NOT NULL; " +
				"END " +
				"IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_employee_assignments') AND name = 'allow_manual_override') " +
				"BEGIN " +
				"    ALTER TABLE kpi_employee_assignments ADD allow_manual_override BIT NOT NULL DEFAULT 1; " +
				"END " +
				"IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('kpi_employee_assignments') AND name = 'is_overridden') " +
				"BEGIN " +
				"    ALTER TABLE kpi_employee_assignments ADD is_overridden BIT NOT NULL DEFAULT 0; " +
				"END";
			jdbcTemplate.execute(sql);
			employeeAssignmentsTableInitialized = true;
		} catch (Exception e) {
			logger.warn("Error initializing kpi_employee_assignments table: " + e.getMessage());
		}
	}

	/**
	 * Save or update KPI assignment for an employee in kpi_employee_assignments
	 */
	@Transactional
	public JSONObject saveEmployeeAssignment(Integer assignmentId, Object employeeId, String assignedBy, Boolean allowManualOverride, Boolean isOverridden) {
		invalidateKpisWithAssignmentsCache();
		initKpiEmployeeAssignmentsTable();
		JSONObject response = new JSONObject();
		try {
			if (assignmentId == null || assignmentId <= 0) {
				response.put("code", 400);
				response.put("description", "Assignment ID is required");
				return response;
			}

			String empIdStr = employeeId != null ? String.valueOf(employeeId).trim() : "";

			// If employeeId is empty, null, or "0", remove employee assignment for this assignment_id
			if (empIdStr.isEmpty() || "null".equalsIgnoreCase(empIdStr) || "0".equals(empIdStr)) {
				String deleteSql = "DELETE FROM kpi_employee_assignments WHERE assignment_id = ?";
				jdbcTemplate.update(deleteSql, assignmentId);
				response.put("code", 200);
				response.put("description", "Thành công (Đã xóa phân công cá nhân)");
				return response;
			}

			boolean allowOverride = allowManualOverride != null ? allowManualOverride : true;
			boolean overridden = isOverridden != null ? isOverridden : false;

			// Check if employee assignment already exists for assignment_id
			String checkSql = "SELECT COUNT(*) FROM kpi_employee_assignments WHERE assignment_id = ?";
			Integer count = jdbcTemplate.queryForObject(checkSql, Integer.class, assignmentId);

			if (count != null && count > 0) {
				String updateSql = "UPDATE kpi_employee_assignments SET employee_id = ?, assigned_date = GETDATE(), assigned_by = ?, allow_manual_override = ?, is_overridden = ? WHERE assignment_id = ?";
				int rows = jdbcTemplate.update(updateSql, empIdStr, assignedBy, allowOverride ? 1 : 0, overridden ? 1 : 0, assignmentId);
				if (rows > 0) {
					Integer empAssignId = jdbcTemplate.queryForObject("SELECT TOP 1 employee_assignment_id FROM kpi_employee_assignments WHERE assignment_id = ?", Integer.class, assignmentId);
					response.put("code", 200);
					response.put("description", "Cập nhật phân công cá nhân thành công");
					response.put("employee_assignment_id", empAssignId);
					response.put("assignment_id", assignmentId);
					response.put("employee_id", empIdStr);
				} else {
					response.put("code", 500);
					response.put("description", "Lỗi cập nhật phân công cá nhân");
				}
			} else {
				String insertSql = "INSERT INTO kpi_employee_assignments (assignment_id, employee_id, assigned_date, assigned_by, allow_manual_override, is_overridden) VALUES (?, ?, GETDATE(), ?, ?, ?)";
				org.springframework.jdbc.support.KeyHolder keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
				int rows = jdbcTemplate.update(con -> {
					PreparedStatement ps = con.prepareStatement(insertSql, java.sql.Statement.RETURN_GENERATED_KEYS);
					ps.setInt(1, assignmentId);
					ps.setString(2, empIdStr);
					ps.setString(3, assignedBy);
					ps.setInt(4, allowOverride ? 1 : 0);
					ps.setInt(5, overridden ? 1 : 0);
					return ps;
				}, keyHolder);
				if (rows > 0) {
					Integer empAssignId = keyHolder.getKey() != null ? keyHolder.getKey().intValue() : null;
					response.put("code", 200);
					response.put("description", "Phân công cá nhân thành công");
					response.put("employee_assignment_id", empAssignId);
					response.put("assignment_id", assignmentId);
					response.put("employee_id", empIdStr);
				} else {
					response.put("code", 500);
					response.put("description", "Lỗi thêm phân công cá nhân");
				}
			}
		} catch (Exception e) {
			logger.error("Error saveEmployeeAssignment: " + e.getMessage(), e);
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	/**
	 * Get employee assignments by department
	 */
	public JSONArray getEmployeeAssignmentsByDepartment(Object departmentId) {
		initKpiEmployeeAssignmentsTable();
		JSONArray jsa = new JSONArray();
		try {
			String sql = "SELECT ea.employee_assignment_id, ea.assignment_id, ea.employee_id, ea.assigned_date, ea.assigned_by, " +
					"ea.allow_manual_override, ea.is_overridden, " +
					"ka.kpi_id, ka.department_id, ka.role, " +
					"kd.kpi_code, kd.name as kpi_name, kd.category, " +
					"ISNULL(u.Email, CAST(ea.employee_id AS VARCHAR(50))) as employee_name, " +
					"u.Email as employee_email " +
					"FROM kpi_employee_assignments ea " +
					"JOIN kpi_assignments ka ON ea.assignment_id = ka.assignment_id " +
					"LEFT JOIN kpi_definitions kd ON ka.kpi_id = kd.kpi_id " +
					"OUTER APPLY (SELECT TOP 1 u.Email FROM users u WHERE CAST(u.ID AS VARCHAR(100)) = CAST(ea.employee_id AS VARCHAR(100))) u " +
					"WHERE ka.department_id = ? " +
					"ORDER BY ea.employee_assignment_id DESC";

			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, String.valueOf(departmentId));
			for (Map<String, Object> row : rows) {
				JSONObject item = new JSONObject();
				item.put("employee_assignment_id", row.get("employee_assignment_id"));
				item.put("assignment_id", row.get("assignment_id"));
				item.put("employee_id", row.get("employee_id"));
				item.put("assigned_date", row.get("assigned_date") != null ? row.get("assigned_date").toString() : "");
				item.put("assigned_by", row.get("assigned_by"));
				item.put("allow_manual_override", Boolean.TRUE.equals(row.get("allow_manual_override")) || "1".equals(String.valueOf(row.get("allow_manual_override"))));
				item.put("is_overridden", Boolean.TRUE.equals(row.get("is_overridden")) || "1".equals(String.valueOf(row.get("is_overridden"))));
				item.put("kpi_id", row.get("kpi_id"));
				item.put("kpi_code", row.get("kpi_code"));
				item.put("kpi_name", row.get("kpi_name"));
				item.put("category", row.get("category"));
				item.put("department_id", row.get("department_id"));
				item.put("role", row.get("role"));
				item.put("employee_name", row.get("employee_name"));
				item.put("employee_email", row.get("employee_email"));
				jsa.put(item);
			}
		} catch (Exception e) {
			logger.error("Error getEmployeeAssignmentsByDepartment: " + e.getMessage(), e);
		}
		return jsa;
	}

	/**
	 * Get KPI assignments by employee_id
	 */
	public JSONArray getEmployeeAssignmentsByEmployee(Integer employeeId) {
		initKpiEmployeeAssignmentsTable();
		JSONArray jsa = new JSONArray();
		try {
			String sql = "SELECT ea.employee_assignment_id, ea.assignment_id, ea.employee_id, ea.assigned_date, ea.assigned_by, " +
					"ea.allow_manual_override, ea.is_overridden, " +
					"ka.kpi_id, ka.department_id, ka.role, " +
					"kd.kpi_code, kd.name as kpi_name, kd.category, kd.unit, kd.measurement, kd.cycle " +
					"FROM kpi_employee_assignments ea " +
					"JOIN kpi_assignments ka ON ea.assignment_id = ka.assignment_id " +
					"LEFT JOIN kpi_definitions kd ON ka.kpi_id = kd.kpi_id " +
					"WHERE ea.employee_id = ? " +
					"ORDER BY ea.employee_assignment_id DESC";

			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, employeeId);
			for (Map<String, Object> row : rows) {
				JSONObject item = new JSONObject();
				item.put("employee_assignment_id", row.get("employee_assignment_id"));
				item.put("assignment_id", row.get("assignment_id"));
				item.put("employee_id", row.get("employee_id"));
				item.put("assigned_date", row.get("assigned_date") != null ? row.get("assigned_date").toString() : "");
				item.put("assigned_by", row.get("assigned_by"));
				item.put("allow_manual_override", Boolean.TRUE.equals(row.get("allow_manual_override")) || "1".equals(String.valueOf(row.get("allow_manual_override"))));
				item.put("is_overridden", Boolean.TRUE.equals(row.get("is_overridden")) || "1".equals(String.valueOf(row.get("is_overridden"))));
				item.put("kpi_id", row.get("kpi_id"));
				item.put("kpi_code", row.get("kpi_code"));
				item.put("kpi_name", row.get("kpi_name"));
				item.put("category", row.get("category"));
				item.put("unit", row.get("unit"));
				item.put("measurement", row.get("measurement"));
				item.put("cycle", row.get("cycle"));
				item.put("department_id", row.get("department_id"));
				item.put("role", row.get("role"));
				jsa.put(item);
			}
		} catch (Exception e) {
			logger.error("Error getEmployeeAssignmentsByEmployee: " + e.getMessage(), e);
		}
		return jsa;
	}

	/**
	 * Get single employee assignment by employee_assignment_id
	 */
	public JSONObject getEmployeeAssignmentById(Integer employeeAssignmentId) {
		initKpiEmployeeAssignmentsTable();
		JSONObject result = new JSONObject();
		try {
			String sql = "SELECT ea.employee_assignment_id, ea.assignment_id, ea.employee_id, ea.assigned_date, ea.assigned_by, " +
					"ea.allow_manual_override, ea.is_overridden, " +
					"ka.kpi_id, ka.department_id, ka.role, " +
					"kd.kpi_code, kd.name as kpi_name, kd.category " +
					"FROM kpi_employee_assignments ea " +
					"JOIN kpi_assignments ka ON ea.assignment_id = ka.assignment_id " +
					"LEFT JOIN kpi_definitions kd ON ka.kpi_id = kd.kpi_id " +
					"WHERE ea.employee_assignment_id = ?";

			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, employeeAssignmentId);
			if (!rows.isEmpty()) {
				Map<String, Object> row = rows.get(0);
				result.put("employee_assignment_id", row.get("employee_assignment_id"));
				result.put("assignment_id", row.get("assignment_id"));
				result.put("employee_id", row.get("employee_id"));
				result.put("assigned_date", row.get("assigned_date") != null ? row.get("assigned_date").toString() : "");
				result.put("assigned_by", row.get("assigned_by"));
				result.put("allow_manual_override", Boolean.TRUE.equals(row.get("allow_manual_override")) || "1".equals(String.valueOf(row.get("allow_manual_override"))));
				result.put("is_overridden", Boolean.TRUE.equals(row.get("is_overridden")) || "1".equals(String.valueOf(row.get("is_overridden"))));
				result.put("kpi_id", row.get("kpi_id"));
				result.put("kpi_code", row.get("kpi_code"));
				result.put("kpi_name", row.get("kpi_name"));
				result.put("category", row.get("category"));
				result.put("department_id", row.get("department_id"));
				result.put("role", row.get("role"));
			}
		} catch (Exception e) {
			logger.error("Error getEmployeeAssignmentById: " + e.getMessage(), e);
		}
		return result;
	}

	/**
	 * Delete employee assignment by employee_assignment_id
	 */
	@Transactional
	public JSONObject deleteEmployeeAssignment(Integer employeeAssignmentId) {
		invalidateKpisWithAssignmentsCache();
		initKpiEmployeeAssignmentsTable();
		JSONObject response = new JSONObject();
		try {
			int rows = jdbcTemplate.update("DELETE FROM kpi_employee_assignments WHERE employee_assignment_id = ?", employeeAssignmentId);
			if (rows > 0) {
				response.put("code", 200);
				response.put("description", "Xóa phân công cá nhân thành công");
				response.put("employee_assignment_id", employeeAssignmentId);
			} else {
				response.put("code", 404);
				response.put("description", "Không tìm thấy phân công cá nhân");
			}
		} catch (Exception e) {
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	/**
	 * Delete employee assignment by assignment_id
	 */
	@Transactional
	public JSONObject deleteEmployeeAssignmentByAssignmentId(Integer assignmentId) {
		invalidateKpisWithAssignmentsCache();
		initKpiEmployeeAssignmentsTable();
		JSONObject response = new JSONObject();
		try {
			int rows = jdbcTemplate.update("DELETE FROM kpi_employee_assignments WHERE assignment_id = ?", assignmentId);
			response.put("code", 200);
			response.put("description", "Thành công");
			response.put("rows_affected", rows);
		} catch (Exception e) {
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	/**
	 * Update override flags on employee assignment
	 */
	@Transactional
	public JSONObject updateEmployeeAssignmentFlags(Integer employeeAssignmentId, Boolean allowManualOverride, Boolean isOverridden) {
		invalidateKpisWithAssignmentsCache();
		initKpiEmployeeAssignmentsTable();
		JSONObject response = new JSONObject();
		try {
			StringBuilder sql = new StringBuilder("UPDATE kpi_employee_assignments SET ");
			List<Object> params = new ArrayList<>();
			if (allowManualOverride != null) {
				sql.append("allow_manual_override = ?, ");
				params.add(allowManualOverride ? 1 : 0);
			}
			if (isOverridden != null) {
				sql.append("is_overridden = ?, ");
				params.add(isOverridden ? 1 : 0);
			}
			if (params.isEmpty()) {
				response.put("code", 400);
				response.put("description", "Không có trạng thái nào cần cập nhật");
				return response;
			}
			sql.setLength(sql.length() - 2);
			sql.append(" WHERE employee_assignment_id = ?");
			params.add(employeeAssignmentId);

			int rows = jdbcTemplate.update(sql.toString(), params.toArray());
			if (rows > 0) {
				response.put("code", 200);
				response.put("description", "Cập nhật trạng thái phân công cá nhân thành công");
				response.put("employee_assignment_id", employeeAssignmentId);
			} else {
				response.put("code", 404);
				response.put("description", "Không tìm thấy phân công cá nhân");
			}
		} catch (Exception e) {
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	/**
	 * Get all KPI assignments for a specific department
	 * 
	 * @param departmentId The department ID
	 * @return JSONArray containing all assignments for the department
	 */
	public JSONArray getAssignmentsByDepartment(Integer departmentId) {
		JSONArray jsaAssignments = new JSONArray();
		try {
			if (departmentId == null || departmentId <= 0) {
				return jsaAssignments; // Return empty array for invalid input
			}

			// Query assignments for the department
			String sql = "SELECT assignment_id, kpi_id, department_id, role, assigned_date, assigned_by " +
					"FROM kpi_assignments " +
					"WHERE department_id = ? " +
					"ORDER BY assignment_id DESC";
			
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, departmentId);
			for (Map<String, Object> row : rows) {
				JSONObject joAssignment = new JSONObject();
				joAssignment.put("assignment_id", row.get("assignment_id"));
				joAssignment.put("kpi_id", row.get("kpi_id"));
				joAssignment.put("department_id", row.get("department_id"));
				joAssignment.put("role", row.get("role"));
				joAssignment.put("assigned_date", row.get("assigned_date"));
				joAssignment.put("assigned_by", row.get("assigned_by"));
				jsaAssignments.put(joAssignment);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return jsaAssignments;
	}

	/**
	 * Get KPI assignments for a department with KPI details (join query)
	 * 
	 * @param departmentId The department ID
	 * @return JSONArray containing assignments with KPI details
	 */
	public JSONArray getAssignmentsWithDetailsForDepartment(Integer departmentId) {
		JSONArray jsaAssignments = new JSONArray();
		try {
			if (departmentId == null || departmentId <= 0) {
				return jsaAssignments;
			}

			// Try to join with kpi_definitions if it exists; if not, return basic assignments
			String sql = "SELECT a.assignment_id, a.kpi_id, a.department_id, a.role, a.assigned_date, a.assigned_by, " +
					"ISNULL(k.kpi_code, '') as kpi_code, ISNULL(k.name, '') as kpi_name, ISNULL(k.category, '') as category " +
					"FROM kpi_assignments a " +
					"LEFT JOIN kpi_definitions k ON a.kpi_id = k.kpi_id " +
					"WHERE a.department_id = ? " +
					"ORDER BY a.assignment_id DESC";
			
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, departmentId);
			for (Map<String, Object> row : rows) {
				JSONObject joAssignment = new JSONObject();
				joAssignment.put("assignment_id", row.get("assignment_id"));
				joAssignment.put("kpi_id", row.get("kpi_id"));
				joAssignment.put("kpi_code", row.get("kpi_code"));
				joAssignment.put("kpi_name", row.get("kpi_name"));
				joAssignment.put("category", row.get("category"));
				joAssignment.put("department_id", row.get("department_id"));
				joAssignment.put("role", row.get("role"));
				joAssignment.put("assigned_date", row.get("assigned_date"));
				joAssignment.put("assigned_by", row.get("assigned_by"));
				jsaAssignments.put(joAssignment);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return jsaAssignments;
	}

	/**
	 * Get all KPI definitions with assignment status for a department.
	 * If a KPI is not assigned to the department, assigned=false and assignment fields are null.
	 * 
	 * @param departmentId The department to check assignments for (can be null to indicate no department)
	 * @return JSONArray of KPIs with assignment status
	 */
	public JSONArray getKpisWithAssignmentStatus(Integer departmentId) {
		JSONArray jsa = new JSONArray();
		try {
			String sql;
			List<Map<String, Object>> rows;
			if (departmentId == null || departmentId <= 0) {
				// No department specified: return all KPIs with assigned=false
				sql = "SELECT k.kpi_id, k.kpi_code, k.name as kpi_name, k.category, k.unit, k.measurement, k.source, k.cycle, "
					+ "NULL as assignment_id, NULL as role, NULL as assigned_date, NULL as assigned_by "
					+ "FROM kpi_definitions k "
					+ "WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) "
					+ "ORDER BY k.kpi_id ASC";
				rows = jdbcTemplate.queryForList(sql);
			} else {
				// Join to assignments for the given department (take any matching assignment)
				sql = "SELECT k.kpi_id, k.kpi_code, k.name as kpi_name, k.category, k.unit, k.measurement, k.source, k.cycle, "
					+ "a.assignment_id, a.role, a.assigned_date, a.assigned_by "
					+ "FROM kpi_definitions k "
					+ "LEFT JOIN (SELECT assignment_id, kpi_id, role, assigned_date, assigned_by FROM kpi_assignments WHERE department_id = ?) a "
					+ "ON a.kpi_id = k.kpi_id "
					+ "WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) "
					+ "ORDER BY k.kpi_id ASC";
				rows = jdbcTemplate.queryForList(sql, departmentId);
			}

			for (Map<String, Object> row : rows) {
				JSONObject jo = new JSONObject();
				jo.put("kpi_id", row.get("kpi_id"));
				jo.put("kpi_code", row.get("kpi_code"));
				jo.put("kpi_name", row.get("kpi_name"));
				jo.put("category", row.get("category"));
				jo.put("unit", row.get("unit"));
				jo.put("measurement", row.get("measurement"));
				jo.put("source", row.get("source"));
				jo.put("cycle", row.get("cycle"));

				Object assignmentId = row.get("assignment_id");
				if (assignmentId == null) {
					jo.put("assigned", false);
					jo.put("assignment_id", JSONObject.NULL);
					jo.put("role", JSONObject.NULL);
					jo.put("assigned_date", JSONObject.NULL);
					jo.put("assigned_by", JSONObject.NULL);
				} else {
					jo.put("assigned", true);
					jo.put("assignment_id", assignmentId);
					jo.put("role", row.get("role"));
					jo.put("assigned_date", row.get("assigned_date"));
					jo.put("assigned_by", row.get("assigned_by"));
				}
				jsa.put(jo);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return jsa;
	}

	/**
	 * Get all KPI definitions along with their assignments and data points.
	 * If a KPI has no assignments, it is marked as unassigned.
	 * 
	 * @return JSONArray of all KPIs with assignments and data points
	 */
	private static JSONArray cachedKpisWithAssignments = null;
	private static long lastKpiAssignmentsCacheTime = 0;
	private static final long KPI_ASSIGNMENTS_CACHE_TTL = 300000; // 5 minutes TTL (invalidated on updates)

	public synchronized void invalidateKpisWithAssignmentsCache() {
		cachedKpisWithAssignments = null;
		lastKpiAssignmentsCacheTime = 0;
	}

	public JSONArray getKpisWithAssignments() {
		long now = System.currentTimeMillis();
		if (cachedKpisWithAssignments != null && (now - lastKpiAssignmentsCacheTime) < KPI_ASSIGNMENTS_CACHE_TTL) {
			return cachedKpisWithAssignments;
		}

		JSONArray jsaResult = new JSONArray();
		try {
			// 1. Fetch all active KPI definitions
			String kpiSql = "SELECT k.kpi_id, k.kpi_code, k.name as kpi_name, k.category, k.unit, k.measurement, k.source, k.cycle, ISNULL(m.weight, 1.0) as weight, " +
							"k.cycle_id, c.cycle_type, k.target, k.target_rationale, " +
							"k.override_deadline_offset_days, k.override_deadline_offset_weeks, k.override_absolute_deadline_date, " +
							"c.default_deadline_offset_days, c.default_deadline_offset_weeks, c.deadline_type, v.vertex_name " +
							"FROM kpi_definitions k WITH (NOLOCK) " +
							"LEFT JOIN vertex_members m WITH (NOLOCK) ON k.kpi_id = m.kpi_id " +
							"LEFT JOIN vertices_def v WITH (NOLOCK) ON m.vertex_id = v.vertex_id " +
							"LEFT JOIN cycle_definitions c WITH (NOLOCK) ON k.cycle_id = c.cycle_id " +
							"WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
							"ORDER BY k.kpi_id ASC OPTION (MAXDOP 1)";
			List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(kpiSql);

			// Map kpi_id -> kpi_code for fallback auto-inference
			java.util.Map<Integer, String> kpiCodeMap = new java.util.HashMap<>();
			for (Map<String, Object> kRow : kpiRows) {
				Integer kId = (Integer) kRow.get("kpi_id");
				String kCode = kRow.get("kpi_code") != null ? kRow.get("kpi_code").toString().trim() : "";
				if (kId != null) {
					kpiCodeMap.put(kId, kCode);
				}
			}

			java.util.Map<Integer, java.util.Map<String, Object>> cyclePeriodMap = new java.util.HashMap<>();
			java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("dd-MM-yyyy");
			java.util.Date refDate = new java.util.Date();

			// 2. Fetch all KPI assignments
			List<Map<String, Object>> assignRows = new ArrayList<>();
			try {
				String assignSql = "SELECT a.assignment_id, a.kpi_id, a.department_id, a.role, a.assigned_date, a.assigned_by, " +
							   "COALESCE(o.ten, o.tenVietTat) as department_name, " +
							   "COALESCE(u.Email, CAST(a.assigned_by AS VARCHAR(100))) as assigned_by_name, " +
							   "u.Email as assigned_by_email, " +
							   "a.update_mode, a.source_system, a.sync_frequency, a.last_synced_at, a.sync_status, a.allow_manual_override " +
							   "FROM kpi_assignments a WITH (NOLOCK) " +
							   "OUTER APPLY (SELECT TOP 1 o.ten, o.tenVietTat FROM orgs o WITH (NOLOCK) WHERE a.department_id = o.id AND (o.IsDeleted = 0 OR o.IsDeleted IS NULL)) o " +
							   "OUTER APPLY (SELECT TOP 1 u.Email FROM users u WITH (NOLOCK) WHERE a.assigned_by = u.ID) u " +
							   "OPTION (MAXDOP 1)";
				
				assignRows = jdbcTemplate.queryForList(assignSql);
			} catch (Exception e) {
				logger.error("Error executing assignSql: " + e.getMessage());
				try {
					String fallbackAssignSql = "SELECT a.assignment_id, a.kpi_id, a.department_id, a.role, a.assigned_date, a.assigned_by, " +
											   "COALESCE(o.ten, o.tenVietTat) as department_name, " +
											   "COALESCE(u.Email, CAST(a.assigned_by AS VARCHAR(100))) as assigned_by_name, " +
											   "u.Email as assigned_by_email " +
											   "FROM kpi_assignments a WITH (NOLOCK) " +
											   "OUTER APPLY (SELECT TOP 1 o.ten, o.tenVietTat FROM orgs o WITH (NOLOCK) WHERE a.department_id = o.id AND (o.IsDeleted = 0 OR o.IsDeleted IS NULL)) o " +
											   "OUTER APPLY (SELECT TOP 1 u.Email FROM users u WITH (NOLOCK) WHERE a.assigned_by = u.ID) u " +
											   "OPTION (MAXDOP 1)";
					assignRows = jdbcTemplate.queryForList(fallbackAssignSql);
				} catch (Exception ex) {
					logger.error("Error executing fallbackAssignSql: " + ex.getMessage());
				}
			}

			// Group assignments by kpi_id (deduplicated by assignment_id)
			java.util.Map<Integer, List<JSONObject>> assignmentsMap = new java.util.HashMap<>();
			java.util.Set<String> seenAssignmentIds = new java.util.HashSet<>();
			for (Map<String, Object> row : assignRows) {
				Integer kpiId = (Integer) row.get("kpi_id");
				if (kpiId != null) {
					Object rawAssignId = row.get("assignment_id");
					if (rawAssignId != null && !seenAssignmentIds.add(String.valueOf(rawAssignId))) {
						continue;
					}
					JSONObject joAssign = new JSONObject();
					joAssign.put("assignment_id", row.get("assignment_id"));
					joAssign.put("department_id", row.get("department_id"));
					joAssign.put("department_name", row.get("department_name") != null ? row.get("department_name").toString() : JSONObject.NULL);
					joAssign.put("role", row.get("role") != null ? row.get("role").toString().trim() : JSONObject.NULL);
					joAssign.put("assigned_date", row.get("assigned_date") != null ? row.get("assigned_date").toString() : JSONObject.NULL);
					joAssign.put("assigned_by", row.get("assigned_by"));
					joAssign.put("assigned_by_name", row.get("assigned_by_name") != null ? row.get("assigned_by_name").toString() : JSONObject.NULL);
					joAssign.put("assigned_by_email", row.get("assigned_by_email") != null ? row.get("assigned_by_email").toString() : JSONObject.NULL);

					// V7: Sync metadata fields with fallback logic
					String kCode = kpiCodeMap.getOrDefault(kpiId, "");
					String rawUpdateMode = row.containsKey("update_mode") && row.get("update_mode") != null ? row.get("update_mode").toString().trim() : null;
					String rawSourceSystem = row.containsKey("source_system") && row.get("source_system") != null ? row.get("source_system").toString().trim() : null;

					String updateMode = "MANUAL";
					String sourceSystem = null;

					if (rawUpdateMode != null && !rawUpdateMode.isEmpty()) {
						updateMode = rawUpdateMode;
						sourceSystem = rawSourceSystem;
					}

					// Auto-infer for known automated KPIs if update_mode is not AUTOMATED in DB
					if (!"AUTOMATED".equalsIgnoreCase(updateMode)) {
						if ("N3.03".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "OPENALEX_SCOPUS_WOS"; }
						else if ("N3.06".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "OPENALEX_PERSONNEL"; }
						else if ("N3.08".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "OPENALEX_SCIMAGO"; }
						else if ("G2.01".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "PERSONNEL_DB"; }
						else if ("G2.05".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "OPENALEX_PERSONNEL"; }
						else if ("K6.05".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "KIEMDINH_TBL_MINHCHUNG"; }
						else if ("D8.07".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "KIEMDINH_TBL_MINHCHUNG"; }
						else if ("D8.04".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "QA_DASHBOARD"; }
						else if ("C5.01".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "QA_CAPA"; }
						else if ("C5.02".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "QA_CAPA"; }
						else if ("C5.03".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "QA_CAPA"; }
						else if ("G2.09".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
						else if ("Q7.04".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
						else if ("H4.02".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
						else if ("H4.03".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
						else if ("H4.04".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
						else if ("H4.05".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
						else if ("T1.07".equalsIgnoreCase(kCode)) { updateMode = "AUTOMATED"; sourceSystem = "SLINK_SURVEY"; }
					}

					KpiSyncScheduleInfo sched = getKpiSyncScheduleInfo(kCode);
					if (sched != null) {
						updateMode = "AUTOMATED";
						sourceSystem = sched.sourceSystem;
					}

					joAssign.put("update_mode", updateMode);
					joAssign.put("source_system", sourceSystem != null ? sourceSystem : JSONObject.NULL);
					String syncFreq = sched != null ? sched.frequency : (row.containsKey("sync_frequency") && row.get("sync_frequency") != null ? row.get("sync_frequency").toString().trim() : ("AUTOMATED".equals(updateMode) ? "MONTHLY" : null));
					String syncFreqLabel = sched != null ? sched.frequencyLabel : (syncFreq != null ? ("DAILY".equalsIgnoreCase(syncFreq) ? "Hằng ngày (01:00 AM)" : ("MONTHLY".equalsIgnoreCase(syncFreq) ? "Hằng tháng (ngày 01)" : syncFreq)) : null);
					joAssign.put("sync_frequency", syncFreq != null ? syncFreq : JSONObject.NULL);
					joAssign.put("sync_frequency_label", syncFreqLabel != null ? syncFreqLabel : JSONObject.NULL);
					joAssign.put("sync_cron", sched != null ? sched.cron : JSONObject.NULL);
					joAssign.put("source_system_label", sched != null ? sched.sourceLabel : (sourceSystem != null ? resolveSourceSystemLabel(sourceSystem) : JSONObject.NULL));
					joAssign.put("last_synced_at", row.containsKey("last_synced_at") && row.get("last_synced_at") != null ? row.get("last_synced_at").toString() : JSONObject.NULL);
					joAssign.put("sync_status", row.containsKey("sync_status") && row.get("sync_status") != null ? row.get("sync_status").toString().trim() : ("AUTOMATED".equals(updateMode) ? "SUCCESS" : JSONObject.NULL));
					Object overrideObj = row.get("allow_manual_override");
					int overrideVal = 1;
					if (overrideObj instanceof Boolean) {
						overrideVal = ((Boolean) overrideObj) ? 1 : 0;
					} else if (overrideObj instanceof Number) {
						overrideVal = ((Number) overrideObj).intValue();
					} else if (overrideObj != null) {
						try { overrideVal = Integer.parseInt(overrideObj.toString().trim()); } catch (Exception ignored) {}
					}
					joAssign.put("allow_manual_override", overrideVal);
					assignmentsMap.computeIfAbsent(kpiId, k -> new ArrayList<>()).add(joAssign);
				}
			}

			// 2b. Fetch and group all Employee KPI assignments (Role C)
			try {
				initKpiEmployeeAssignmentsTable();
				String empAssignSql = "SELECT ea.employee_assignment_id, ea.assignment_id, ea.employee_id, ea.assigned_date, ea.assigned_by, " +
									  "ea.allow_manual_override, ea.is_overridden, " +
									  "ka.kpi_id, ka.department_id, " +
									  "COALESCE(o.ten, o.tenVietTat) as department_name, " +
									  "COALESCE(u.Email, CAST(ea.employee_id AS VARCHAR(100))) as employee_name, " +
									  "u.Email as employee_email " +
									  "FROM kpi_employee_assignments ea WITH (NOLOCK) " +
									  "JOIN kpi_assignments ka WITH (NOLOCK) ON ea.assignment_id = ka.assignment_id " +
									  "OUTER APPLY (SELECT TOP 1 o.ten, o.tenVietTat FROM orgs o WITH (NOLOCK) WHERE ka.department_id = o.id AND (o.IsDeleted = 0 OR o.IsDeleted IS NULL)) o " +
									  "OUTER APPLY (SELECT TOP 1 u.Email FROM users u WITH (NOLOCK) WHERE CAST(u.ID AS VARCHAR(100)) = CAST(ea.employee_id AS VARCHAR(100)) OR u.Email = CAST(ea.employee_id AS VARCHAR(100))) u " +
									  "OPTION (MAXDOP 1)";
				List<Map<String, Object>> empRows = new ArrayList<>();
				try {
					empRows = jdbcTemplate.queryForList(empAssignSql);
				} catch (Exception exPrimary) {
					logger.warn("Primary empAssignSql failed, trying fallback empAssignSql: " + exPrimary.getMessage());
					String fallbackEmpSql = "SELECT ea.employee_assignment_id, ea.assignment_id, ea.employee_id, ea.assigned_date, ea.assigned_by, " +
											"ka.kpi_id, ka.department_id, " +
											"COALESCE(o.ten, o.tenVietTat) as department_name, " +
											"COALESCE(u.Email, CAST(ea.employee_id AS VARCHAR(100))) as employee_name, " +
											"u.Email as employee_email " +
											"FROM kpi_employee_assignments ea WITH (NOLOCK) " +
											"JOIN kpi_assignments ka WITH (NOLOCK) ON ea.assignment_id = ka.assignment_id " +
											"OUTER APPLY (SELECT TOP 1 o.ten, o.tenVietTat FROM orgs o WITH (NOLOCK) WHERE ka.department_id = o.id AND (o.IsDeleted = 0 OR o.IsDeleted IS NULL)) o " +
											"OUTER APPLY (SELECT TOP 1 u.Email FROM users u WITH (NOLOCK) WHERE CAST(u.ID AS VARCHAR(100)) = CAST(ea.employee_id AS VARCHAR(100)) OR u.Email = CAST(ea.employee_id AS VARCHAR(100))) u " +
											"OPTION (MAXDOP 1)";
					empRows = jdbcTemplate.queryForList(fallbackEmpSql);
				}
				logger.info("Found " + empRows.size() + " employee assignment rows (Role C)");
				java.util.Set<String> seenEmpAssignmentIds = new java.util.HashSet<>();
				for (Map<String, Object> eRow : empRows) {
					Integer kpiId = (Integer) eRow.get("kpi_id");
					if (kpiId != null) {
						Object rawEmpAssignId = eRow.get("employee_assignment_id");
						if (rawEmpAssignId != null && !seenEmpAssignmentIds.add(String.valueOf(rawEmpAssignId))) {
							continue;
						}
						JSONObject joEmp = new JSONObject();
						joEmp.put("employee_assignment_id", eRow.get("employee_assignment_id"));
						joEmp.put("assignment_id", eRow.get("assignment_id"));
						joEmp.put("department_id", eRow.get("department_id"));
						joEmp.put("department_name", eRow.get("department_name") != null ? eRow.get("department_name").toString() : JSONObject.NULL);
						joEmp.put("role", "C");
						joEmp.put("assigned_to", eRow.get("employee_id") != null ? eRow.get("employee_id").toString() : JSONObject.NULL);
						joEmp.put("assigned_to_name", eRow.get("employee_name") != null ? eRow.get("employee_name").toString() : JSONObject.NULL);
						joEmp.put("assigned_to_email", eRow.get("employee_email") != null ? eRow.get("employee_email").toString() : JSONObject.NULL);
						joEmp.put("assigned_by", eRow.get("assigned_by") != null ? eRow.get("assigned_by").toString() : JSONObject.NULL);
						joEmp.put("assigned_date", eRow.get("assigned_date") != null ? eRow.get("assigned_date").toString() : JSONObject.NULL);
						joEmp.put("allow_manual_override", eRow.containsKey("allow_manual_override") && eRow.get("allow_manual_override") != null ? (Boolean.TRUE.equals(eRow.get("allow_manual_override")) || "1".equals(String.valueOf(eRow.get("allow_manual_override")))) : true);
						joEmp.put("is_overridden", eRow.containsKey("is_overridden") && eRow.get("is_overridden") != null ? (Boolean.TRUE.equals(eRow.get("is_overridden")) || "1".equals(String.valueOf(eRow.get("is_overridden")))) : false);

						assignmentsMap.computeIfAbsent(kpiId, k -> new ArrayList<>()).add(joEmp);
					}
				}
			} catch (Exception ex) {
				logger.error("Error fetching employee assignments in getKpisWithAssignments: " + ex.getMessage(), ex);
			}

			// 3. Fetch all KPI data points
			List<Map<String, Object>> dpRows = new ArrayList<>();
			try {
				String dpSql = "SELECT dp.data_id, dp.kpi_id, dp.period_id, dp.actual_value, k.target, dp.status_id, dp.updated_at, " +
							   "dp.department_id, dp.notes, dp.evidence_link, dp.evidence_file_name, dp.evidence_file_size, " +
							   "dp.evidence_file_uploaded_at, dp.is_approved, dp.approved_by, dp.approved_at, " +
							   "dp.entry_source, dp.is_auto_locked, dp.locked_at, dp.locked_by, pi.period_code, " +
							   "pi.start_date, pi.end_date, " +
							   "u.Email AS approved_by_name " +
							   "FROM kpi_data_points dp WITH (NOLOCK) " +
							   "INNER JOIN kpi_definitions k WITH (NOLOCK) ON dp.kpi_id = k.kpi_id " +
							   "LEFT JOIN period_instances pi WITH (NOLOCK) ON dp.period_id = pi.period_id " +
							   "OUTER APPLY (SELECT TOP 1 u.Email FROM users u WITH (NOLOCK) WHERE dp.approved_by = u.ID) u " +
							   "ORDER BY dp.data_id DESC OPTION (MAXDOP 1)";
				dpRows = jdbcTemplate.queryForList(dpSql);
			} catch (Exception e) {
				logger.error("Error executing dpSql: " + e.getMessage());
				try {
					String fallbackDpSql = "SELECT dp.data_id, dp.kpi_id, dp.period_id, dp.actual_value, k.target, dp.status_id, dp.updated_at, dp.department_id, dp.notes, dp.evidence_link, dp.evidence_file_name, dp.evidence_file_size, dp.evidence_file_uploaded_at, dp.is_approved, dp.approved_by, dp.approved_at, pi.period_code, pi.start_date, pi.end_date " +
										   "FROM kpi_data_points dp WITH (NOLOCK) " +
										   "INNER JOIN kpi_definitions k WITH (NOLOCK) ON dp.kpi_id = k.kpi_id " +
										   "LEFT JOIN period_instances pi WITH (NOLOCK) ON dp.period_id = pi.period_id " +
										   "ORDER BY dp.data_id DESC OPTION (MAXDOP 1)";
					dpRows = jdbcTemplate.queryForList(fallbackDpSql);
				} catch (Exception ex) {
					logger.error("Error executing fallbackDpSql: " + ex.getMessage());
				}
			}
 
			// Group data points by kpi_id (deduplicated by data_id)
			java.util.Map<Integer, List<JSONObject>> dpMap = new java.util.HashMap<>();
			java.util.Set<String> seenDataIds = new java.util.HashSet<>();
			for (Map<String, Object> row : dpRows) {
				Integer kpiId = (Integer) row.get("kpi_id");
				if (kpiId != null) {
					Object rawDataId = row.get("data_id");
					if (rawDataId != null && !seenDataIds.add(String.valueOf(rawDataId))) {
						continue;
					}
					JSONObject joDp = new JSONObject();
					joDp.put("data_id", row.get("data_id"));
					joDp.put("period_id", row.get("period_id"));
					Object periodCodeObj = row.get("period_code");
					String periodCodeStr = periodCodeObj != null ? periodCodeObj.toString() : null;
					joDp.put("period", periodCodeStr != null ? periodCodeStr : row.get("period_id"));
					joDp.put("period_code", periodCodeStr != null ? periodCodeStr : JSONObject.NULL);
					joDp.put("period_name", periodCodeStr != null ? formatPeriodDisplay(periodCodeStr) : JSONObject.NULL);
					joDp.put("start_date", row.get("start_date") != null ? row.get("start_date").toString() : JSONObject.NULL);
					joDp.put("end_date", row.get("end_date") != null ? row.get("end_date").toString() : JSONObject.NULL);
					
					Object targetObj = row.get("target");
					Object targetVal = JSONObject.NULL;
					if (targetObj != null) {
						try {
							targetVal = Double.parseDouble(targetObj.toString().trim());
						} catch (Exception e) {
							targetVal = targetObj.toString();
						}
					}
					joDp.put("target_value", targetVal);
					
					joDp.put("actual_value", row.get("actual_value"));
					joDp.put("status_id", row.get("status_id"));
					joDp.put("status", row.get("status_id"));
					joDp.put("updated_at", row.get("updated_at") != null ? row.get("updated_at").toString() : JSONObject.NULL);
					joDp.put("department_id", row.get("department_id") != null ? row.get("department_id") : JSONObject.NULL);
					joDp.put("notes", row.get("notes") != null ? row.get("notes").toString() : JSONObject.NULL);
					joDp.put("evidence_link", row.get("evidence_link") != null ? row.get("evidence_link").toString() : JSONObject.NULL);
					joDp.put("evidence_file_name", row.get("evidence_file_name") != null ? row.get("evidence_file_name").toString() : JSONObject.NULL);
					joDp.put("evidence_file_size", row.get("evidence_file_size") != null ? row.get("evidence_file_size").toString() : JSONObject.NULL);
					joDp.put("evidence_file_uploaded_at", row.get("evidence_file_uploaded_at") != null ? row.get("evidence_file_uploaded_at").toString() : JSONObject.NULL);
					joDp.put("is_approved", row.get("is_approved") != null ? ((Number) row.get("is_approved")).intValue() : 0);
					joDp.put("approved_by", row.get("approved_by") != null ? row.get("approved_by").toString() : JSONObject.NULL);
					joDp.put("approved_by_name", row.get("approved_by_name") != null ? row.get("approved_by_name").toString() : JSONObject.NULL);
					joDp.put("approved_at", row.get("approved_at") != null ? row.get("approved_at").toString() : JSONObject.NULL);
					joDp.put("entry_source", row.get("entry_source") != null ? row.get("entry_source").toString() : JSONObject.NULL);
					boolean isAutoLocked = row.get("is_auto_locked") != null && (Boolean.TRUE.equals(row.get("is_auto_locked")) || "1".equals(row.get("is_auto_locked").toString()));
					joDp.put("is_auto_locked", isAutoLocked);
					joDp.put("locked_at", row.get("locked_at") != null ? row.get("locked_at").toString() : JSONObject.NULL);
					joDp.put("locked_by", row.get("locked_by") != null ? row.get("locked_by").toString() : JSONObject.NULL);

					dpMap.computeIfAbsent(kpiId, k -> new ArrayList<>()).add(joDp);
				}
			}

			// 4. Assemble the final result
			for (Map<String, Object> kpiRow : kpiRows) {
				Integer kpiId = (Integer) kpiRow.get("kpi_id");
				JSONObject joKpi = new JSONObject();
				joKpi.put("kpi_id", kpiId);
				joKpi.put("kpi_code", kpiRow.get("kpi_code"));
				joKpi.put("kpi_name", kpiRow.get("kpi_name"));
				joKpi.put("category", kpiRow.get("category"));
				joKpi.put("unit", kpiRow.get("unit"));
				joKpi.put("measurement", kpiRow.get("measurement"));
				joKpi.put("source", kpiRow.get("source"));
				joKpi.put("cycle", kpiRow.get("cycle"));
				joKpi.put("weight", kpiRow.get("weight") != null ? ((Number) kpiRow.get("weight")).doubleValue() : 1.0);
				joKpi.put("vertex_name", kpiRow.get("vertex_name") != null ? kpiRow.get("vertex_name") : JSONObject.NULL);
				
				Object targetObj = kpiRow.get("target");
				Object targetVal = JSONObject.NULL;
				if (targetObj != null) {
					try {
						targetVal = Double.parseDouble(targetObj.toString().trim());
					} catch (Exception e) {
						targetVal = targetObj.toString();
					}
				}
				joKpi.put("target", targetVal);
				joKpi.put("target_rationale", kpiRow.get("target_rationale") != null ? kpiRow.get("target_rationale").toString() : "");

				Integer cycleId = kpiRow.get("cycle_id") != null ? ((Number) kpiRow.get("cycle_id")).intValue() : null;
				String cycleType = (String) kpiRow.get("cycle_type");
				java.util.Date targetDeadline = null;
				Integer targetPeriodId = null;
				String targetPeriodCode = null;
				java.sql.Date targetStartDate = null;
				java.sql.Date targetEndDate = null;

				String currentKpiCode = kpiRow.get("kpi_code") != null ? kpiRow.get("kpi_code").toString().trim().toUpperCase() : "";
				boolean isKpiAutomated = isAutomatedKpi(currentKpiCode, null);
				if (!isKpiAutomated && assignmentsMap.containsKey(kpiId)) {
					List<JSONObject> aList = assignmentsMap.get(kpiId);
					if (aList != null) {
						for (JSONObject aObj : aList) {
							if ("AUTOMATED".equalsIgnoreCase(aObj.optString("update_mode"))) {
								isKpiAutomated = true;
								break;
							}
						}
					}
				}

				if (cycleId != null && cycleType != null) {
					Map<String, Object> cInfo = cyclePeriodMap.get(cycleId);
					if (cInfo == null) {
						cInfo = new java.util.HashMap<>();
						int currPid = getOrCreatePeriodInstance(cycleId, cycleType, refDate);
						List<Map<String, Object>> currPDetail = jdbcTemplate.queryForList("SELECT period_code, start_date, end_date FROM period_instances WITH (NOLOCK) WHERE period_id = ?", currPid);
						java.sql.Date cEndDate = null;
						java.sql.Date cStart = null;
						String cCode = null;
						if (!currPDetail.isEmpty()) {
							cCode = (String) currPDetail.get(0).get("period_code");
							cStart = (java.sql.Date) currPDetail.get(0).get("start_date");
							cEndDate = (java.sql.Date) currPDetail.get(0).get("end_date");
						}

						Calendar prevCal = Calendar.getInstance();
						if (cStart != null) {
							prevCal.setTime(cStart);
						} else {
							prevCal.setTime(refDate);
						}
						prevCal.add(Calendar.DAY_OF_YEAR, -1);
						int prevPid = getOrCreatePeriodInstance(cycleId, cycleType, prevCal.getTime());
						List<Map<String, Object>> prevPDetail = jdbcTemplate.queryForList("SELECT period_code, start_date, end_date FROM period_instances WITH (NOLOCK) WHERE period_id = ?", prevPid);
						java.sql.Date pEndDate = null;
						java.sql.Date pStart = null;
						String pCode = null;
						if (!prevPDetail.isEmpty()) {
							pCode = (String) prevPDetail.get(0).get("period_code");
							pStart = (java.sql.Date) prevPDetail.get(0).get("start_date");
							pEndDate = (java.sql.Date) prevPDetail.get(0).get("end_date");
						}

						cInfo.put("currPid", currPid);
						cInfo.put("cCode", cCode);
						cInfo.put("cStartDate", cStart);
						cInfo.put("cEndDate", cEndDate);
						cInfo.put("prevPid", prevPid);
						cInfo.put("pCode", pCode);
						cInfo.put("pStartDate", pStart);
						cInfo.put("pEndDate", pEndDate);
						cyclePeriodMap.put(cycleId, cInfo);
					}

					java.sql.Date cStartDate = (java.sql.Date) cInfo.get("cStartDate");
					java.sql.Date cEndDate = (java.sql.Date) cInfo.get("cEndDate");
					java.sql.Date pStartDate = (java.sql.Date) cInfo.get("pStartDate");
					java.sql.Date pEndDate = (java.sql.Date) cInfo.get("pEndDate");

					List<JSONObject> kpiDps = dpMap.get(kpiId);
					boolean isCurrInProgress = (cEndDate != null && refDate.before(cEndDate));
					if (isKpiAutomated) {
						// For automated KPIs: if current in-progress period has no data yet, prefer the latest completed period with data
						Integer currPid = (Integer) cInfo.get("currPid");
						boolean currHasData = false;
						if (currPid != null && kpiDps != null) {
							for (JSONObject dpObj : kpiDps) {
								if (currPid.equals(dpObj.optInt("period_id")) && !dpObj.isNull("actual_value")) {
									currHasData = true;
									break;
								}
							}
						}
						if (currHasData || cInfo.get("prevPid") == null) {
							targetPeriodId = currPid;
							targetPeriodCode = (String) cInfo.get("cCode");
							targetStartDate = cStartDate;
							targetEndDate = cEndDate;
						} else {
							targetPeriodId = (Integer) cInfo.get("prevPid");
							targetPeriodCode = (String) cInfo.get("pCode");
							targetStartDate = pStartDate;
							targetEndDate = pEndDate;
						}
					} else {
						// For manual KPIs, current active period is the in-progress calendar/academic period (e.g. Năm 2026)
						targetPeriodId = (Integer) cInfo.get("currPid");
						targetPeriodCode = (String) cInfo.get("cCode");
						targetStartDate = cStartDate;
						targetEndDate = cEndDate;
					}
					java.sql.Date effectiveEndDate = cEndDate;

					if (kpiRow.get("override_absolute_deadline_date") != null) {
						targetDeadline = (java.sql.Date) kpiRow.get("override_absolute_deadline_date");
					} else if (effectiveEndDate != null) {
						int offsetDays = kpiRow.get("override_deadline_offset_days") != null ? ((Number) kpiRow.get("override_deadline_offset_days")).intValue() : 
							(kpiRow.get("default_deadline_offset_days") != null ? ((Number) kpiRow.get("default_deadline_offset_days")).intValue() : 0);
						int offsetWeeks = kpiRow.get("override_deadline_offset_weeks") != null ? ((Number) kpiRow.get("override_deadline_offset_weeks")).intValue() : 
							(kpiRow.get("default_deadline_offset_weeks") != null ? ((Number) kpiRow.get("default_deadline_offset_weeks")).intValue() : 0);
						String deadlineType = kpiRow.get("deadline_type") != null ? (String) kpiRow.get("deadline_type") : "CALENDAR";
						
						targetDeadline = calculateDeadline(effectiveEndDate, offsetDays, offsetWeeks, deadlineType);
					}
				}
				
				joKpi.put("deadline", targetDeadline != null ? sdf.format(targetDeadline) : JSONObject.NULL);
				joKpi.put("period_id", targetPeriodId != null ? targetPeriodId : JSONObject.NULL);
				joKpi.put("period", targetPeriodCode != null ? targetPeriodCode : JSONObject.NULL);
				joKpi.put("period_name", targetPeriodCode != null ? formatPeriodDisplay(targetPeriodCode) : JSONObject.NULL);
				joKpi.put("start_date", targetStartDate != null ? targetStartDate.toString() : JSONObject.NULL);
				joKpi.put("end_date", targetEndDate != null ? targetEndDate.toString() : JSONObject.NULL);
				joKpi.put("cycle_type", cycleType != null ? cycleType : JSONObject.NULL);
				joKpi.put("update_mode", isKpiAutomated ? "AUTOMATED" : "MANUAL");

				KpiSyncScheduleInfo kpiSched = getKpiSyncScheduleInfo(currentKpiCode);
				List<JSONObject> assignments = assignmentsMap.get(kpiId);
				if (kpiSched != null) {
					joKpi.put("sync_frequency", kpiSched.frequency);
					joKpi.put("sync_frequency_label", kpiSched.frequencyLabel);
					joKpi.put("sync_cron", kpiSched.cron);
					joKpi.put("source_system", kpiSched.sourceSystem);
					joKpi.put("source_system_label", kpiSched.sourceLabel);
				} else {
					JSONObject roleAAssign = null;
					if (assignments != null) {
						for (JSONObject aObj : assignments) {
							String aRole = aObj.isNull("role") ? "" : aObj.optString("role", "").trim();
							if (aRole.isEmpty() || "A".equalsIgnoreCase(aRole)) {
								roleAAssign = aObj;
								break;
							}
						}
					}
					if (roleAAssign != null && "AUTOMATED".equalsIgnoreCase(roleAAssign.optString("update_mode", ""))) {
						String aSys = roleAAssign.isNull("source_system") ? null : roleAAssign.optString("source_system", null);
						String aSysLabel = roleAAssign.isNull("source_system_label") ? resolveSourceSystemLabel(aSys) : roleAAssign.optString("source_system_label", null);
						String aFreq = roleAAssign.isNull("sync_frequency") ? null : roleAAssign.optString("sync_frequency", null);
						String aFreqLabel = roleAAssign.isNull("sync_frequency_label") ? null : roleAAssign.optString("sync_frequency_label", null);
						joKpi.put("sync_frequency", aFreq != null ? aFreq : JSONObject.NULL);
						joKpi.put("sync_frequency_label", aFreqLabel != null ? aFreqLabel : JSONObject.NULL);
						joKpi.put("sync_cron", JSONObject.NULL);
						joKpi.put("source_system", aSys != null ? aSys : JSONObject.NULL);
						joKpi.put("source_system_label", aSysLabel != null ? aSysLabel : JSONObject.NULL);
					} else {
						joKpi.put("sync_frequency", JSONObject.NULL);
						joKpi.put("sync_frequency_label", JSONObject.NULL);
						joKpi.put("sync_cron", JSONObject.NULL);
						joKpi.put("source_system", JSONObject.NULL);
						joKpi.put("source_system_label", JSONObject.NULL);
					}
				}
				String lastSyncedAt = null;
				String syncStatus = null;
				if (assignments != null && !assignments.isEmpty()) {
					for (JSONObject aObj : assignments) {
						if (!aObj.isNull("last_synced_at")) {
							lastSyncedAt = aObj.getString("last_synced_at");
						}
						if (!aObj.isNull("sync_status")) {
							syncStatus = aObj.getString("sync_status");
						}
					}
				}

				List<JSONObject> dataPoints = dpMap.get(kpiId);
				if (lastSyncedAt == null && dataPoints != null && !dataPoints.isEmpty()) {
					for (JSONObject dpObj : dataPoints) {
						if (!dpObj.isNull("updated_at")) {
							lastSyncedAt = dpObj.getString("updated_at");
							break;
						}
					}
				}
				joKpi.put("last_synced_at", lastSyncedAt != null ? lastSyncedAt : JSONObject.NULL);
				joKpi.put("sync_status", syncStatus != null ? syncStatus : (isKpiAutomated ? "SUCCESS" : JSONObject.NULL));
				if (assignments == null || assignments.isEmpty()) {
					joKpi.put("assignment_status", "unassigned");
					joKpi.put("assignments", new JSONArray());
				} else {
					joKpi.put("assignment_status", "assigned");
					JSONArray jsaAssigns = new JSONArray();
					for (JSONObject joAssign : assignments) {
						jsaAssigns.put(joAssign);
					}
					joKpi.put("assignments", jsaAssigns);
				}

				// dataPoints already fetched above
				JSONArray jsaDps = new JSONArray();
				if (dataPoints != null) {
					for (JSONObject joDp : dataPoints) {
						jsaDps.put(joDp);
					}
				}
				joKpi.put("data_points", jsaDps);

				jsaResult.put(joKpi);
			}
			cachedKpisWithAssignments = jsaResult;
			lastKpiAssignmentsCacheTime = now;
		} catch (Exception e) {
			e.printStackTrace();
		}
		return jsaResult;
	}


	/**
	 * Get vertex data (KPI definitions, assignments, and integrated data points containing normalized scores)
	 * filtered by a specific category.
	 * * @param category the category to filter by
	 * @return JSONArray of KPIs belonging to the category, with their associated assignments and combined data points.
	 */
	public JSONArray getVertexDataByCategory(String category) {
	    JSONArray jsaResult = new JSONArray();
	    try {
	        // 1. Fetch KPI definitions matching category
	        String kpiSql = "SELECT k.kpi_id, k.kpi_code, k.name as kpi_name, k.category, k.unit, k.measurement, k.source, k.cycle, ISNULL(m.weight, 1.0) as weight, v.vertex_name " +
	                        "FROM kpi_definitions k " +
	                        "LEFT JOIN vertex_members m ON k.kpi_id = m.kpi_id " +
	                        "LEFT JOIN vertices_def v ON m.vertex_id = v.vertex_id " +
	                        "WHERE k.category = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
	                        "ORDER BY k.kpi_id ASC";
	        List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(kpiSql, category);

	        // Extract KPIs IDs to target sub-queries for optimized fetch performance
	        if (kpiRows.isEmpty()) {
	            return jsaResult;
	        }

	        // 2. Fetch KPI assignments only for the scoped category 
	        String assignSql = "SELECT a.assignment_id, a.kpi_id, a.department_id, a.role, a.assigned_date, a.assigned_by " +
	                           "FROM kpi_assignments a " +
	                           "INNER JOIN kpi_definitions k ON a.kpi_id = k.kpi_id " +
	                           "WHERE k.category = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL)";
	        List<Map<String, Object>> assignRows = jdbcTemplate.queryForList(assignSql, category);

	        // Group assignments by kpi_id
	        Map<Integer, List<JSONObject>> assignmentsMap = new HashMap<>();
	        for (Map<String, Object> row : assignRows) {
	            Integer kpiId = (Integer) row.get("kpi_id");
	            if (kpiId != null) {
	                JSONObject joAssign = new JSONObject();
	                joAssign.put("assignment_id", row.get("assignment_id"));
	                joAssign.put("department_id", row.get("department_id"));
	                joAssign.put("role", row.get("role") != null ? row.get("role").toString().trim() : JSONObject.NULL);
	                joAssign.put("assigned_date", row.get("assigned_date") != null ? row.get("assigned_date").toString() : JSONObject.NULL);
	                joAssign.put("assigned_by", row.get("assigned_by"));
	                
	                assignmentsMap.computeIfAbsent(kpiId, k -> new ArrayList<>()).add(joAssign);
	            }
	        }

	        // 3. Fetch integrated KPI data points (Now contains actual, target, and normalized_score combined)
	        String dpSql = "SELECT dp.data_id, dp.kpi_id, dp.period_id, dp.actual_value, dp.target_value, dp.normalized_score, " +
	                       "dp.status_id, dp.updated_at, dp.department_id, dp.notes, dp.evidence_link, " +
	                       "dp.evidence_file_name, dp.evidence_file_size, dp.evidence_file_uploaded_at, pi.period_code, pi.start_date, pi.end_date " +
	                       "FROM kpi_data_points dp " +
	                       "INNER JOIN kpi_definitions k ON dp.kpi_id = k.kpi_id " +
	                       "LEFT JOIN period_instances pi ON dp.period_id = pi.period_id " +
	                       "WHERE k.category = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL)";
	        List<Map<String, Object>> dpRows = jdbcTemplate.queryForList(dpSql, category);

	        // Group combined data points by kpi_id
	        Map<Integer, List<JSONObject>> dpMap = new HashMap<>();
	        for (Map<String, Object> row : dpRows) {
	            Integer kpiId = (Integer) row.get("kpi_id");
	            if (kpiId != null) {
	                JSONObject joDp = new JSONObject();
	                joDp.put("data_id", row.get("data_id"));
	                joDp.put("period_id", row.get("period_id"));
	                joDp.put("period", row.get("period_code") != null ? row.get("period_code") : row.get("period_id"));
	                joDp.put("start_date", row.get("start_date") != null ? row.get("start_date").toString() : JSONObject.NULL);
	                joDp.put("end_date", row.get("end_date") != null ? row.get("end_date").toString() : JSONObject.NULL);
	                joDp.put("actual_value", row.get("actual_value") != null ? ((Number) row.get("actual_value")).doubleValue() : JSONObject.NULL);
	                
	                Object targetObj = row.get("target");
	                Object targetVal = JSONObject.NULL;
	                if (targetObj != null) {
	                    try {
	                        targetVal = Double.parseDouble(targetObj.toString().trim());
	                    } catch (Exception e) {
	                        targetVal = targetObj.toString();
	                    }
	                }
	                joDp.put("target_value", targetVal);
	                
	                // Mapped from combined table layout
	                joDp.put("normalized_value", row.get("normalized_value") != null ? ((Number) row.get("normalized_value")).doubleValue() : JSONObject.NULL);
	                
	                joDp.put("status_id", row.get("status_id"));
	                joDp.put("status", row.get("status_id"));
	                joDp.put("updated_at", row.get("updated_at") != null ? row.get("updated_at").toString() : JSONObject.NULL);
	                joDp.put("department_id", row.get("department_id") != null ? row.get("department_id") : JSONObject.NULL);
	                joDp.put("notes", row.get("notes") != null ? row.get("notes").toString() : JSONObject.NULL);
	                joDp.put("evidence_link", row.get("evidence_link") != null ? row.get("evidence_link").toString() : JSONObject.NULL);
	                joDp.put("evidence_file_name", row.get("evidence_file_name") != null ? row.get("evidence_file_name").toString() : JSONObject.NULL);
	                joDp.put("evidence_file_size", row.get("evidence_file_size") != null ? row.get("evidence_file_size").toString() : JSONObject.NULL);
	                joDp.put("evidence_file_uploaded_at", row.get("evidence_file_uploaded_at") != null ? row.get("evidence_file_uploaded_at").toString() : JSONObject.NULL);

	                dpMap.computeIfAbsent(kpiId, k -> new ArrayList<>()).add(joDp);
	            }
	        }

	        // 4. Assemble clean structural object tree
	        for (Map<String, Object> kpiRow : kpiRows) {
	            Integer kpiId = (Integer) kpiRow.get("kpi_id");
	            JSONObject joKpi = new JSONObject();
	            joKpi.put("kpi_id", kpiId);
	            joKpi.put("kpi_code", kpiRow.get("kpi_code"));
	            joKpi.put("kpi_name", kpiRow.get("kpi_name"));
	            joKpi.put("category", kpiRow.get("category"));
	            joKpi.put("unit", kpiRow.get("unit"));
	            joKpi.put("measurement", kpiRow.get("measurement"));
	            joKpi.put("source", kpiRow.get("source"));
	            joKpi.put("cycle", kpiRow.get("cycle"));
	            joKpi.put("weight", kpiRow.get("weight") != null ? ((Number) kpiRow.get("weight")).doubleValue() : 1.0);
	            joKpi.put("vertex_name", kpiRow.get("vertex_name") != null ? kpiRow.get("vertex_name") : JSONObject.NULL);

	            // Populate Assignments Mapping
	            List<JSONObject> assignments = assignmentsMap.get(kpiId);
	            if (assignments == null || assignments.isEmpty()) {
	                joKpi.put("assignment_status", "unassigned");
	                joKpi.put("assignments", new JSONArray());
	            } else {
	                joKpi.put("assignment_status", "assigned");
	                JSONArray jsaAssigns = new JSONArray();
	                for (JSONObject joAssign : assignments) {
	                    jsaAssigns.put(joAssign);
	                }
	                joKpi.put("assignments", jsaAssigns);
	            }

	            // Populate Optimized Data points node (which now natively holds normalized values!)
	            List<JSONObject> dataPoints = dpMap.get(kpiId);
	            JSONArray jsaDps = new JSONArray();
	            if (dataPoints != null) {
	                for (JSONObject joDp : dataPoints) {
	                    jsaDps.put(joDp);
	                }
	            }
	            joKpi.put("data_points", jsaDps);

	            // Backward Compatibility: Keeps frontend components from breaking if they look for the legacy node
	            joKpi.put("normalized_values", jsaDps); 

	            jsaResult.put(joKpi);
	        }
	    } catch (Exception e) {
	        e.printStackTrace();
	    }
	    return jsaResult;
	}

	@Transactional
	public JSONObject updateKpiWeights(JSONArray weightsArray) {
		invalidateKpisWithAssignmentsCache();
		JSONObject response = new JSONObject();
		try {
			String getKpiInfo = "SELECT kpi_code FROM kpi_definitions WHERE kpi_id = ?";
			String getVertexId = "SELECT vertex_id FROM vertices_def WHERE vertex_code = ?";
			initKpiDefinitionLogsTable();
			String getOldWeight = "SELECT weight FROM vertex_members WHERE kpi_id = ?";
			String checkExists = "SELECT COUNT(*) FROM vertex_members WHERE kpi_id = ?";
			String updateSql = "UPDATE vertex_members SET weight = ? WHERE kpi_id = ?";
			String insertSql = "INSERT INTO vertex_members (vertex_id, kpi_id, weight) VALUES (?, ?, ?)";
			String logWeightSql = "INSERT INTO kpi_definition_logs (kpi_id, kpi_code, field_name, field_label, old_value, new_value, modified_by, modified_at) " +
			                      "VALUES (?, ?, 'weight', N'Trọng số đóng góp', ?, ?, 'Admin', GETDATE())";
			
			for (int i = 0; i < weightsArray.length(); i++) {
				JSONObject item = weightsArray.getJSONObject(i);
				int kpiId = item.getInt("kpi_id");
				double weight = item.getDouble("weight");
				
				// 1. Resolve vertex_code from kpi_code
				String kpiCode = jdbcTemplate.queryForObject(getKpiInfo, String.class, kpiId);
				if (kpiCode == null || kpiCode.isEmpty()) {
					continue;
				}
				String vertexCode = kpiCode.substring(0, 1);
				
				// 2. Get vertex_id from vertices_def
				Integer vertexId = jdbcTemplate.queryForObject(getVertexId, Integer.class, vertexCode);
				if (vertexId == null) {
					continue;
				}
				
				// 3. Update or Insert with change audit
				Integer exists = jdbcTemplate.queryForObject(checkExists, Integer.class, kpiId);
				if (exists != null && exists > 0) {
					Double oldWeight = null;
					try {
						oldWeight = jdbcTemplate.queryForObject(getOldWeight, Double.class, kpiId);
					} catch (Exception ignored) {}
					jdbcTemplate.update(updateSql, weight, kpiId);
					if (oldWeight != null && Math.abs(oldWeight - weight) > 0.001) {
						try {
							jdbcTemplate.update(logWeightSql, kpiId, kpiCode, String.valueOf(oldWeight), String.valueOf(weight));
						} catch (Exception ignored) {}
					}
				} else {
					jdbcTemplate.update(insertSql, vertexId, kpiId, weight);
					try {
						jdbcTemplate.update(logWeightSql, kpiId, kpiCode, "1.0", String.valueOf(weight));
					} catch (Exception ignored) {}
				}
			}
			invalidateKpisWithAssignmentsCache();
			recalculateAllVertexValues();
			response.put("code", 200);
			response.put("description", "Thành công");
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	/**
	 * Recalculate and synchronize vertex (dimension) target values, actual values,
	 * and completion scores whenever KPI target values or definitions are updated.
	 *
	 * @param kpiId Optional KPI ID
	 * @param kpiCode Optional KPI Code (e.g. "T1.03")
	 * @param category Optional KPI Category (e.g. "T – Đào tạo & Người học")
	 * @return JSONObject containing summary of recalculated vertices
	 */
	@Transactional
	public JSONObject recalculateVertexValues(Integer kpiId, String kpiCode, String category) {
		JSONObject result = new JSONObject();
		try {
			// 1. Resolve vertex code ('T', 'G', 'N', 'H', 'C', 'K', 'Q', 'D')
			String vertexCode = null;
			if (kpiCode != null && !kpiCode.trim().isEmpty()) {
				vertexCode = kpiCode.trim().substring(0, 1).toUpperCase();
			} else if (category != null && !category.trim().isEmpty()) {
				vertexCode = category.trim().substring(0, 1).toUpperCase();
			} else if (kpiId != null && kpiId > 0) {
				try {
					String resolvedCode = jdbcTemplate.queryForObject(
						"SELECT kpi_code FROM kpi_definitions WHERE kpi_id = ?", String.class, kpiId
					);
					if (resolvedCode != null && !resolvedCode.trim().isEmpty()) {
						vertexCode = resolvedCode.trim().substring(0, 1).toUpperCase();
					}
				} catch (Exception ignored) {}
			}

			if (vertexCode == null || vertexCode.isEmpty()) {
				return recalculateAllVertexValues();
			}

			// 2. Ensure member KPIs are mapped in vertex_members
			String ensureMembersSql = 
				"INSERT INTO dbo.vertex_members (vertex_id, kpi_id, weight) " +
				"SELECT v.vertex_id, k.kpi_id, 1.0 " +
				"FROM dbo.kpi_definitions k " +
				"JOIN dbo.vertices_def v ON UPPER(SUBSTRING(k.kpi_code, 1, 1)) = v.vertex_code " +
				"WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
				"  AND v.vertex_code = ? " +
				"  AND NOT EXISTS (SELECT 1 FROM dbo.vertex_members vm WHERE vm.kpi_id = k.kpi_id)";
			try {
				jdbcTemplate.update(ensureMembersSql, vertexCode);
			} catch (Exception ex) {
				logger.warn("Could not auto-populate vertex_members for {}: {}", vertexCode, ex.getMessage());
			}

			// 3. Recalculate vertex target value for kpi_vertex_threshold_zones
			Map<String, String> primaryKpiMap = new HashMap<>();
			primaryKpiMap.put("T", "T1.03");
			primaryKpiMap.put("G", "G2.01");
			primaryKpiMap.put("N", "N3.03");
			primaryKpiMap.put("H", "H4.08");
			primaryKpiMap.put("C", "C5.02");
			primaryKpiMap.put("K", "K6.01");
			primaryKpiMap.put("Q", "Q7.02");
			primaryKpiMap.put("D", "D8.01");

			String primaryCode = primaryKpiMap.get(vertexCode);
			Double newVertexTarget = null;

			// If this dimension has a primary KPI, fetch its target
			if (primaryCode != null) {
				try {
					List<Map<String, Object>> pKpiRows = jdbcTemplate.queryForList(
						"SELECT target FROM kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
						primaryCode
					);
					if (!pKpiRows.isEmpty() && pKpiRows.get(0).get("target") != null) {
						newVertexTarget = Double.parseDouble(pKpiRows.get(0).get("target").toString().trim());
					}
				} catch (Exception ignored) {}
			}

			// Fallback to weighted target of active member KPIs if primary not found
			if (newVertexTarget == null) {
				try {
					String avgTargetSql = 
						"SELECT ROUND(SUM(CASE WHEN k.kpi_code = 'T1.05' THEN -1.0 ELSE 1.0 END * TRY_CAST(k.target AS FLOAT) * ISNULL(vm.weight, 1.0)) / " +
						"NULLIF(SUM(CASE WHEN TRY_CAST(k.target AS FLOAT) IS NOT NULL THEN ISNULL(vm.weight, 1.0) ELSE 0 END), 0), 2) " +
						"FROM kpi_definitions k " +
						"LEFT JOIN vertex_members vm ON k.kpi_id = vm.kpi_id " +
						"WHERE (k.kpi_code LIKE ? OR k.category LIKE ?) AND (k.is_deleted = 0 OR k.is_deleted IS NULL)";
					newVertexTarget = jdbcTemplate.queryForObject(avgTargetSql, Double.class, vertexCode + "%", vertexCode + "%");
				} catch (Exception ignored) {}
			}

			if (newVertexTarget != null) {
				String updateZoneSql = 
					"UPDATE dbo.kpi_vertex_threshold_zones " +
					"SET target_value = ?, updated_at = SYSDATETIME() " +
					"WHERE dimension_code = ?";
				jdbcTemplate.update(updateZoneSql, newVertexTarget, vertexCode);
				result.put("dimension_code", vertexCode);
				result.put("target_value", newVertexTarget);
			}

			// 4. Ensure target_value and score columns exist in vertex_results
			try {
				jdbcTemplate.execute(
					"IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('dbo.vertex_results') AND name = 'target_value') " +
					"    ALTER TABLE dbo.vertex_results ADD target_value FLOAT NULL; " +
					"IF NOT EXISTS (SELECT 1 FROM sys.columns WHERE object_id = OBJECT_ID('dbo.vertex_results') AND name = 'score') " +
					"    ALTER TABLE dbo.vertex_results ADD score FLOAT NULL;"
				);
			} catch (Exception ignored) {}

			// 5. Recalculate vertex_results for all periods that have data points for this vertex
			String mergeResultsSql = 
				"MERGE dbo.vertex_results AS target " +
				"USING ( " +
				"    SELECT " +
				"        vm.vertex_id, " +
				"        dp.period_id, " +
				"        ROUND(SUM(CASE WHEN k.kpi_code = 'T1.05' THEN -1.0 ELSE 1.0 END * CAST(dp.actual_value AS FLOAT) * ISNULL(vm.weight, 1.0)) / NULLIF(SUM(ISNULL(vm.weight, 1.0)), 0), 2) AS calculated_value, " +
				"        ROUND(SUM(CASE WHEN k.kpi_code = 'T1.05' THEN -1.0 ELSE 1.0 END * TRY_CAST(k.target AS FLOAT) * ISNULL(vm.weight, 1.0)) / NULLIF(SUM(CASE WHEN TRY_CAST(k.target AS FLOAT) IS NOT NULL THEN ISNULL(vm.weight, 1.0) ELSE 0 END), 0), 2) AS target_value, " +
				"        ROUND( " +
				"            (SUM(CASE WHEN k.kpi_code = 'T1.05' THEN -1.0 ELSE 1.0 END * CAST(dp.actual_value AS FLOAT) * ISNULL(vm.weight, 1.0)) / NULLIF(SUM(ISNULL(vm.weight, 1.0)), 0)) " +
				"            / NULLIF((SUM(CASE WHEN k.kpi_code = 'T1.05' THEN -1.0 ELSE 1.0 END * TRY_CAST(k.target AS FLOAT) * ISNULL(vm.weight, 1.0)) / NULLIF(SUM(CASE WHEN TRY_CAST(k.target AS FLOAT) IS NOT NULL THEN ISNULL(vm.weight, 1.0) ELSE 0 END), 0)), 0) " +
				"            * 100.0, 1 " +
				"        ) AS score, " +
				"        1 AS status_id, " +
				"        1 AS updated_by " +
				"    FROM dbo.vertex_members vm " +
				"    JOIN dbo.vertices_def vd ON vm.vertex_id = vd.vertex_id " +
				"    JOIN dbo.kpi_definitions k ON vm.kpi_id = k.kpi_id " +
				"    JOIN dbo.kpi_data_points dp ON vm.kpi_id = dp.kpi_id " +
				"    WHERE vd.vertex_code = ? AND dp.actual_value IS NOT NULL AND (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
				"    GROUP BY vm.vertex_id, dp.period_id " +
				") AS source " +
				"ON (target.vertex_id = source.vertex_id AND target.period_id = source.period_id) " +
				"WHEN MATCHED THEN " +
				"    UPDATE SET " +
				"        target.calculated_value = source.calculated_value, " +
				"        target.target_value = source.target_value, " +
				"        target.score = source.score, " +
				"        target.updated_at = GETDATE() " +
				"WHEN NOT MATCHED THEN " +
				"    INSERT (vertex_id, period_id, calculated_value, target_value, score, status_id, updated_by, updated_at) " +
				"    VALUES (source.vertex_id, source.period_id, source.calculated_value, source.target_value, source.score, source.status_id, source.updated_by, GETDATE());";
			
			try {
				int mergedCount = jdbcTemplate.update(mergeResultsSql, vertexCode);
				result.put("merged_results_count", mergedCount);
			} catch (Exception ex) {
				logger.warn("Could not merge vertex_results for {}: {}", vertexCode, ex.getMessage());
			}

			invalidateKpisWithAssignmentsCache();
			result.put("success", true);
		} catch (Exception e) {
			logger.error("Error recalculating vertex values: " + e.getMessage(), e);
			result.put("success", false);
			result.put("error", e.getMessage());
		}
		return result;
	}

	@Transactional
	public JSONObject recalculateAllVertexValues() {
		JSONObject result = new JSONObject();
		String[] allVertices = {"T", "G", "N", "H", "C", "K", "Q", "D"};
		JSONArray jsa = new JSONArray();
		for (String vCode : allVertices) {
			JSONObject r = recalculateVertexValues(null, vCode + "1.01", null);
			jsa.put(r);
		}
		invalidateKpisWithAssignmentsCache();
		result.put("success", true);
		result.put("recalculated_vertices", jsa);
		return result;
	}

	public JSONObject getDeadlinesConfig() {
		JSONObject response = new JSONObject();
		try {
			// Ensure defaults exist
			String countSql = "SELECT COUNT(*) FROM cycle_definitions";
			Integer count = 0;
			try {
				count = jdbcTemplate.queryForObject(countSql, Integer.class);
			} catch (Exception e) {
				System.err.println("Error checking cycle_definitions: " + e.getMessage());
			}
			if (count == null || count == 0) {
				try {
					jdbcTemplate.update("INSERT INTO cycle_definitions (cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type) VALUES ('GLOBAL_DEFAULT', 1, 1, 12, 0, 5, 0, 'BUSINESS')");
					jdbcTemplate.update("INSERT INTO cycle_definitions (cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type) VALUES ('monthly', 1, 1, 1, 0, 5, 0, 'CALENDAR')");
					jdbcTemplate.update("INSERT INTO cycle_definitions (cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type) VALUES ('quarterly', 1, 1, 3, 0, 15, 0, 'CALENDAR')");
					jdbcTemplate.update("INSERT INTO cycle_definitions (cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type) VALUES ('semester', 1, 1, 6, 0, 15, 0, 'CALENDAR')");
					jdbcTemplate.update("INSERT INTO cycle_definitions (cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type) VALUES ('yearly', 1, 1, 12, 0, 30, 0, 'CALENDAR')");
				} catch (Exception ex) {
					ex.printStackTrace();
				}
			}

			// 1. Fetch cycle defaults
			JSONArray jsaCycleDefaults = new JSONArray();
			JSONObject joGlobalDefault = null;

			String sqlCycles = "SELECT cycle_id, cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type FROM cycle_definitions";
			List<Map<String, Object>> cycleRows = jdbcTemplate.queryForList(sqlCycles);
			for (Map<String, Object> row : cycleRows) {
				JSONObject joCycle = new JSONObject();
				joCycle.put("cycle_id", row.get("cycle_id"));
				String cycleType = (String) row.get("cycle_type");
				joCycle.put("cycle_type", cycleType);
				joCycle.put("start_month", row.get("start_month"));
				joCycle.put("start_day", row.get("start_day"));
				joCycle.put("duration_months", row.get("duration_months"));
				joCycle.put("duration_weeks", row.get("duration_weeks"));
				joCycle.put("default_deadline_offset_days", row.get("default_deadline_offset_days"));
				joCycle.put("default_deadline_offset_weeks", row.get("default_deadline_offset_weeks"));
				joCycle.put("deadline_type", row.get("deadline_type"));

				if ("GLOBAL_DEFAULT".equalsIgnoreCase(cycleType)) {
					joGlobalDefault = joCycle;
				} else {
					jsaCycleDefaults.put(joCycle);
				}
			}

			if (joGlobalDefault == null) {
				joGlobalDefault = new JSONObject();
				joGlobalDefault.put("cycle_type", "GLOBAL_DEFAULT");
				joGlobalDefault.put("default_deadline_offset_days", 5);
				joGlobalDefault.put("default_deadline_offset_weeks", 0);
				joGlobalDefault.put("deadline_type", "BUSINESS");
			}

			response.put("globalDefault", joGlobalDefault);
			response.put("cycleDefaults", jsaCycleDefaults);
			response.put("entryPolicy", getEntryPolicy());

			// 2. Fetch KPIs and deadline settings
			JSONArray jsaKpis = new JSONArray();
			String sqlKpis = "SELECT k.kpi_id, k.kpi_code, k.name, k.category, k.cycle, k.cycle_id, " +
							 "k.override_deadline_offset_days, k.override_deadline_offset_weeks, k.override_absolute_deadline_date " +
							 "FROM kpi_definitions k " +
							 "WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
							 "ORDER BY k.kpi_code ASC";
			List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(sqlKpis);
			for (Map<String, Object> row : kpiRows) {
				JSONObject joKpi = new JSONObject();
				joKpi.put("kpi_id", row.get("kpi_id"));
				joKpi.put("kpi_code", row.get("kpi_code"));
				joKpi.put("kpi_name", row.get("name"));
				joKpi.put("category", row.get("category"));
				joKpi.put("cycle", row.get("cycle"));
				joKpi.put("cycle_id", row.get("cycle_id") != null ? row.get("cycle_id") : JSONObject.NULL);
				joKpi.put("override_deadline_offset_days", row.get("override_deadline_offset_days") != null ? row.get("override_deadline_offset_days") : JSONObject.NULL);
				joKpi.put("override_deadline_offset_weeks", row.get("override_deadline_offset_weeks") != null ? row.get("override_deadline_offset_weeks") : JSONObject.NULL);
				joKpi.put("override_absolute_deadline_date", row.get("override_absolute_deadline_date") != null ? row.get("override_absolute_deadline_date").toString() : JSONObject.NULL);
				jsaKpis.put(joKpi);
			}
			response.put("kpis", jsaKpis);
			response.put("code", 200);
			response.put("description", "Thành công");
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	@Transactional
	public JSONObject saveCycleDefaults(JSONArray cycles) {
		JSONObject response = new JSONObject();
		try {
			String updateSql = "UPDATE cycle_definitions SET default_deadline_offset_days = ?, default_deadline_offset_weeks = ?, deadline_type = ? WHERE cycle_type = ?";
			String checkSql = "SELECT COUNT(*) FROM cycle_definitions WHERE cycle_type = ?";
			String insertSql = "INSERT INTO cycle_definitions (cycle_type, start_month, start_day, duration_months, duration_weeks, default_deadline_offset_days, default_deadline_offset_weeks, deadline_type) VALUES (?, 1, 1, 1, 0, ?, ?, ?)";

			for (int i = 0; i < cycles.length(); i++) {
				JSONObject c = cycles.getJSONObject(i);
				String cycleType = c.optString("cycle_type");
				if (cycleType.isEmpty()) {
					continue;
				}
				int offsetDays = c.optInt("default_deadline_offset_days", 0);
				int offsetWeeks = c.optInt("default_deadline_offset_weeks", 0);
				String deadlineType = c.optString("deadline_type", "CALENDAR");

				Integer exists = jdbcTemplate.queryForObject(checkSql, Integer.class, cycleType);
				if (exists != null && exists > 0) {
					jdbcTemplate.update(updateSql, offsetDays, offsetWeeks, deadlineType, cycleType);
				} else {
					jdbcTemplate.update(insertSql, cycleType, offsetDays, offsetWeeks, deadlineType);
				}
			}
			response.put("code", 200);
			response.put("description", "Thành công");
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	@Transactional
	public JSONObject saveKpiDeadlineOverride(int kpiId, Boolean hasOverride, Integer offsetDays, Integer offsetWeeks, String absoluteDate) {
		JSONObject response = new JSONObject();
		try {
			String sql = "UPDATE kpi_definitions SET override_deadline_offset_days = ?, override_deadline_offset_weeks = ?, override_absolute_deadline_date = ? WHERE kpi_id = ?";
			
			if (hasOverride == null || !hasOverride) {
				jdbcTemplate.update(sql, null, null, null, kpiId);
			} else {
				java.sql.Date dateVal = null;
				if (absoluteDate != null && !absoluteDate.trim().isEmpty()) {
					try {
						dateVal = java.sql.Date.valueOf(absoluteDate.trim());
					} catch (Exception ex) {
						System.err.println("Invalid date format: " + absoluteDate);
					}
				}
				jdbcTemplate.update(sql, offsetDays, offsetWeeks, dateVal, kpiId);
			}
			response.put("code", 200);
			response.put("description", "Thành công");
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Database error: " + e.getMessage());
		}
		return response;
	}

	public static class CalculatedPeriod {
		public String code;
		public java.sql.Date startDate;
		public java.sql.Date endDate;
	}

	public Date calculateDeadline(Date endDate, int offsetDays, int offsetWeeks, String deadlineType) {
		Calendar cal = Calendar.getInstance();
		cal.setTime(endDate);
		
		if (offsetWeeks > 0) {
			cal.add(Calendar.WEEK_OF_YEAR, offsetWeeks);
		}
		
		boolean isBusiness = "BUSINESS".equalsIgnoreCase(deadlineType);
		if (offsetDays > 0) {
			int added = 0;
			while (added < offsetDays) {
				cal.add(Calendar.DAY_OF_YEAR, 1);
				if (isBusiness) {
					int dayOfWeek = cal.get(Calendar.DAY_OF_WEEK);
					if (dayOfWeek != Calendar.SATURDAY && dayOfWeek != Calendar.SUNDAY) {
						added++;
					}
				} else {
					added++;
				}
			}
		}
		
		cal.set(Calendar.HOUR_OF_DAY, 23);
		cal.set(Calendar.MINUTE, 59);
		cal.set(Calendar.SECOND, 59);
		cal.set(Calendar.MILLISECOND, 999);
		
		return cal.getTime();
	}

	public CalculatedPeriod calculatePeriod(int cycleId, String cycleType, Date date) {
		CalculatedPeriod cp = new CalculatedPeriod();
		Calendar cal = Calendar.getInstance();
		cal.setTime(date);
		int year = cal.get(Calendar.YEAR);
		int month = cal.get(Calendar.MONTH) + 1; // 1-indexed

		if ("term".equalsIgnoreCase(cycleType)) {
			if (month >= 8 || month == 1) {
				int startYear = (month == 1) ? year - 1 : year;
				cal.set(startYear, 7, 1, 0, 0, 0); // Aug 1
				cp.startDate = new java.sql.Date(cal.getTimeInMillis());
				cal.set(startYear + 1, 0, 31, 23, 59, 59); // Jan 31
				cp.endDate = new java.sql.Date(cal.getTimeInMillis());
				cp.code = startYear + "-HK1";
			} else if (month >= 2 && month <= 5) {
				cal.set(year, 1, 1, 0, 0, 0); // Feb 1
				cp.startDate = new java.sql.Date(cal.getTimeInMillis());
				cal.set(year, 5, 30, 23, 59, 59); // Jun 30
				cp.endDate = new java.sql.Date(cal.getTimeInMillis());
				cp.code = year + "-HK2";
			} else { // month 6 and 7
				cal.set(year, 5, 1, 0, 0, 0); // Jun 1
				cp.startDate = new java.sql.Date(cal.getTimeInMillis());
				cal.set(year, 7, 31, 23, 59, 59); // Aug 31
				cp.endDate = new java.sql.Date(cal.getTimeInMillis());
				cp.code = year + "-HK3";
			}
			return cp;
		}

		List<Map<String, Object>> cycleDefs = jdbcTemplate.queryForList(
			"SELECT start_month, start_day, duration_months, duration_weeks FROM cycle_definitions WHERE cycle_id = ?", cycleId);
		
		int startMonth = 1;
		int startDay = 1;
		int durationMonths = 1;
		int durationWeeks = 0;
		if (!cycleDefs.isEmpty()) {
			Map<String, Object> row = cycleDefs.get(0);
			if (row.get("start_month") != null) startMonth = ((Number) row.get("start_month")).intValue();
			if (row.get("start_day") != null) startDay = ((Number) row.get("start_day")).intValue();
			if (row.get("duration_months") != null) durationMonths = ((Number) row.get("duration_months")).intValue();
			if (row.get("duration_weeks") != null) durationWeeks = ((Number) row.get("duration_weeks")).intValue();
		}

		Calendar anchorCal = Calendar.getInstance();
		anchorCal.setTime(date);
		anchorCal.set(Calendar.HOUR_OF_DAY, 0);
		anchorCal.set(Calendar.MINUTE, 0);
		anchorCal.set(Calendar.SECOND, 0);
		anchorCal.set(Calendar.MILLISECOND, 0);
		
		anchorCal.set(Calendar.YEAR, year);
		anchorCal.set(Calendar.MONTH, startMonth - 1);
		anchorCal.set(Calendar.DAY_OF_MONTH, startDay);
		
		int anchorYear = year;
		if (date.before(anchorCal.getTime())) {
			anchorYear = year - 1;
			anchorCal.set(Calendar.YEAR, anchorYear);
		}

		Calendar periodStart = (Calendar) anchorCal.clone();
		Calendar periodEnd = (Calendar) anchorCal.clone();
		
		if (durationWeeks > 0) {
			while (true) {
				periodEnd = (Calendar) periodStart.clone();
				periodEnd.add(Calendar.WEEK_OF_YEAR, durationWeeks);
				if (!date.before(periodStart.getTime()) && date.before(periodEnd.getTime())) {
					break;
				}
				periodStart.add(Calendar.WEEK_OF_YEAR, durationWeeks);
			}
			periodEnd.add(Calendar.DAY_OF_YEAR, -1);
			cp.startDate = new java.sql.Date(periodStart.getTimeInMillis());
			cp.endDate = new java.sql.Date(periodEnd.getTimeInMillis());
			cp.code = anchorYear + "-W" + periodStart.get(Calendar.WEEK_OF_YEAR);
		} else {
			if (durationMonths <= 0) durationMonths = 1;
			while (true) {
				periodEnd = (Calendar) periodStart.clone();
				periodEnd.add(Calendar.MONTH, durationMonths);
				if (!date.before(periodStart.getTime()) && date.before(periodEnd.getTime())) {
					break;
				}
				periodStart.add(Calendar.MONTH, durationMonths);
			}
			periodEnd.add(Calendar.DAY_OF_YEAR, -1);
			cp.startDate = new java.sql.Date(periodStart.getTimeInMillis());
			cp.endDate = new java.sql.Date(periodEnd.getTimeInMillis());

			if (durationMonths == 12) {
				if (startMonth == 9) {
					cp.code = anchorYear + "-" + (anchorYear + 1);
				} else {
					cp.code = String.valueOf(anchorYear);
				}
			} else if (durationMonths == 6) {
				int sMonth = periodStart.get(Calendar.MONTH) + 1;
				if (sMonth >= 9 || sMonth < 2) {
					cp.code = anchorYear + "-S1";
				} else {
					cp.code = anchorYear + "-S2";
				}
			} else if (durationMonths == 3) {
				int sMonth = periodStart.get(Calendar.MONTH) + 1;
				int qIdx = 1;
				if (sMonth >= 12 || sMonth < 3) qIdx = 2;
				else if (sMonth >= 3 && sMonth < 6) qIdx = 3;
				else if (sMonth >= 6 && sMonth < 9) qIdx = 4;
				cp.code = anchorYear + "-Q" + qIdx;
			} else if (durationMonths == 1) {
				int pYear = periodStart.get(Calendar.YEAR);
				int pMonth = periodStart.get(Calendar.MONTH) + 1;
				cp.code = String.format("%d-%02d", pYear, pMonth);
			} else {
				cp.code = anchorYear + "-P" + (periodStart.get(Calendar.MONTH) / durationMonths + 1);
			}
		}

		return cp;
	}

	public static class KpiSyncScheduleInfo {
		public final String frequency;
		public final String frequencyLabel;
		public final String cron;
		public final String sourceSystem;
		public final String sourceLabel;

		public KpiSyncScheduleInfo(String frequency, String frequencyLabel, String cron, String sourceSystem, String sourceLabel) {
			this.frequency = frequency;
			this.frequencyLabel = frequencyLabel;
			this.cron = cron;
			this.sourceSystem = sourceSystem;
			this.sourceLabel = sourceLabel;
		}
	}

	public static KpiSyncScheduleInfo getKpiSyncScheduleInfo(String kpiCode) {
		if (kpiCode == null) return null;
		String code = kpiCode.trim().toUpperCase();
		switch (code) {
			case "G2.09":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:15 AM)", "0 15 1 * * ?", "SLINK_SURVEY", "Hệ thống Khảo sát S-Link");
			case "Q7.04":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:15 AM)", "0 15 1 * * ?", "SLINK_SURVEY", "Đồng bộ khảo sát từ S-Link");
			case "H4.02":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:20 AM)", "0 20 1 * * ?", "SLINK_SURVEY", "Khảo sát Sinh viên S-Link");
			case "H4.03":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:25 AM)", "0 25 1 * * ?", "SLINK_SURVEY", "Khảo sát Sinh viên S-Link");
			case "H4.04":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:30 AM)", "0 30 1 * * ?", "SLINK_SURVEY", "Khảo sát Sinh viên S-Link");
			case "H4.05":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:35 AM)", "0 35 1 * * ?", "SLINK_SURVEY", "Khảo sát Sinh viên S-Link");
			case "T1.07":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:40 AM)", "0 40 1 * * ?", "SLINK_SURVEY", "Khảo sát Sinh viên S-Link");
			case "D8.04":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:00 AM)", "0 0 1 * * ?", "QA_DASHBOARD", "Dashboard QA (Hệ thống dữ liệu QA)");
			case "C5.01":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:00 AM)", "0 0 1 * * ?", "QA_CAPA", "Hệ thống QA CAPA");
			case "C5.02":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:00 AM)", "0 0 1 * * ?", "QA_CAPA", "Hệ thống QA CAPA");
			case "C5.03":
				return new KpiSyncScheduleInfo("DAILY", "Hằng ngày (01:00 AM)", "0 0 1 * * ?", "QA_CAPA", "Hệ thống QA CAPA");
			case "N3.03":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:20)", "0 20 0 1 * ?", "OPENALEX_SCOPUS_WOS", "OpenAlex + Scopus/WoS");
			case "N3.06":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:10)", "0 10 0 1 * ?", "OPENALEX_PERSONNEL", "OpenAlex + Nhân sự");
			case "N3.08":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:15)", "0 15 0 1 * ?", "OPENALEX_SCIMAGO", "OpenAlex + SCImago");
			case "G2.01":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:15)", "0 15 0 1 * ?", "PERSONNEL_DB", "Đồng bộ từ S-Link");
			case "G2.05":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:20)", "0 20 0 1 * ?", "OPENALEX_PERSONNEL", "OpenAlex + Nhân sự");
			case "K6.05":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:25)", "0 25 0 1 * ?", "KIEMDINH_TBL_MINHCHUNG", "Kiểm định (TBL_Minhchung)");
			case "D8.07":
				return new KpiSyncScheduleInfo("MONTHLY", "Hằng tháng (ngày 01 lúc 00:30)", "0 30 0 1 * ?", "KIEMDINH_TBL_MINHCHUNG", "Kiểm định");
			default:
				return null;
		}
	}

	public static String resolveSourceSystemLabel(String sourceSystem) {
		if (sourceSystem == null) return null;
		String code = sourceSystem.trim();
		if (code.isEmpty()) return null;
		switch (code.toUpperCase()) {
			case "OPENALEX_SCOPUS_WOS":
				return "OpenAlex + Scopus/WoS";
			case "OPENALEX_PERSONNEL":
				return "OpenAlex + Nhân sự";
			case "OPENALEX_SCIMAGO":
				return "OpenAlex + SCImago";
			case "PERSONNEL_DB":
				return "Đồng bộ từ S-Link";
			case "KIEMDINH_TBL_MINHCHUNG":
				return "Kiểm định";
			case "SIS":
				return "Hệ thống quản lý SV (SIS)";
			case "LMS_MOODLE":
				return "LMS Moodle";
			case "QA_DASHBOARD":
				return "Dashboard QA";
			case "QA_CAPA":
				return "Hệ thống QA CAPA";
			case "SLINK_SURVEY":
				return "Hệ thống Khảo sát S-Link";
			default:
				return code;
		}
	}

	public static boolean isAutomatedKpi(String kpiCode, String updateMode) {
		if ("AUTOMATED".equalsIgnoreCase(updateMode)) return true;
		if (kpiCode == null) return false;
		String code = kpiCode.trim().toUpperCase();
		return code.equals("N3.03") || code.equals("N3.06") || code.equals("N3.08")
			|| code.equals("G2.01") || code.equals("G2.05")
			|| code.equals("K6.05") || code.equals("D8.07")
			|| code.equals("D8.04")
			|| code.equals("C5.01") || code.equals("C5.02") || code.equals("C5.03") || code.equals("G2.09") || code.equals("Q7.04")
			|| code.equals("H4.02") || code.equals("H4.03") || code.equals("H4.04") || code.equals("H4.05")
			|| code.equals("T1.07");
	}

	public int getOrCreatePeriodInstance(int cycleId, String cycleType, Date date) {
		String sql = "SELECT period_id FROM period_instances WHERE cycle_id = ? AND ? BETWEEN start_date AND end_date";
		List<Integer> ids = jdbcTemplate.query(sql, (rs, rowNum) -> rs.getInt("period_id"), cycleId, new java.sql.Date(date.getTime()));
		if (!ids.isEmpty()) {
			return ids.get(0);
		}

		CalculatedPeriod cp = calculatePeriod(cycleId, cycleType, date);

		try {
			String insertSql = "INSERT INTO period_instances (cycle_id, period_code, start_date, end_date) VALUES (?, ?, ?, ?)";
			jdbcTemplate.update(insertSql, cycleId, cp.code, cp.startDate, cp.endDate);
			
			return jdbcTemplate.queryForObject("SELECT period_id FROM period_instances WHERE cycle_id = ? AND period_code = ? AND start_date = ?", 
				Integer.class, cycleId, cp.code, cp.startDate);
		} catch (Exception e) {
			try {
				return jdbcTemplate.queryForObject(sql, Integer.class, cycleId, new java.sql.Date(date.getTime()));
			} catch (Exception ex) {
				ex.printStackTrace();
				throw new RuntimeException("Error getting/creating period instance: " + e.getMessage());
			}
		}
	}

	@Transactional
	public JSONObject saveKpiValue(int kpiId, Object deptId, Double actualValue, String notes, String evidenceLink, String fileName, String fileSize, int userId, boolean isAdmin, Date referenceDate) {
		return saveKpiValue(kpiId, deptId, actualValue, notes, evidenceLink, fileName, fileSize, userId, isAdmin, referenceDate, null, null, false);
	}

	@Transactional
	public JSONObject saveKpiValue(int kpiId, Object deptId, Double actualValue, String notes, String evidenceLink, String fileName, String fileSize, int userId, boolean isAdmin, Date referenceDate, Integer explicitPeriodId, String explicitPeriodCode, Boolean isBackfill) {
		invalidateKpisWithAssignmentsCache();
		JSONObject response = new JSONObject();
		try {
			String kpiQuery = "SELECT k.cycle_id, c.cycle_type FROM kpi_definitions k JOIN cycle_definitions c ON k.cycle_id = c.cycle_id WHERE k.kpi_id = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL)";
			System.out.println("Executing KPI Query: " + kpiQuery);
			List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(kpiQuery, kpiId);
			
			System.out.println("KPI Rows: " + kpiRows);
			
			if (kpiRows.isEmpty()) {
				response.put("code", 404);
				response.put("description", "Không tìm thấy chỉ số KPI.");
				return response;
			}
			int cycleId = ((Number) kpiRows.get(0).get("cycle_id")).intValue();
			String cycleType = (String) kpiRows.get(0).get("cycle_type");

			Date refDate = referenceDate != null ? referenceDate : new Date();
			int currPeriodId = getOrCreatePeriodInstance(cycleId, cycleType, refDate);
			
			List<Map<String, Object>> currPeriodInfo = jdbcTemplate.queryForList("SELECT start_date FROM period_instances WHERE period_id = ?", currPeriodId);
			java.sql.Date currStartDate = (java.sql.Date) currPeriodInfo.get(0).get("start_date");
			Calendar prevCal = Calendar.getInstance();
			prevCal.setTime(currStartDate);
			prevCal.add(Calendar.DAY_OF_YEAR, -1);
			int prevPeriodId = getOrCreatePeriodInstance(cycleId, cycleType, prevCal.getTime());

			List<Map<String, Object>> prevPeriodInfo = jdbcTemplate.queryForList("SELECT end_date FROM period_instances WHERE period_id = ?", prevPeriodId);
			java.sql.Date prevEndDate = (java.sql.Date) prevPeriodInfo.get(0).get("end_date");
			
			List<Map<String, Object>> deadlineConfig = jdbcTemplate.queryForList(
				"SELECT override_deadline_offset_days, override_deadline_offset_weeks, override_absolute_deadline_date, " +
				"default_deadline_offset_days, default_deadline_offset_weeks, deadline_type " +
				"FROM kpi_definitions k LEFT JOIN cycle_definitions c ON k.cycle_id = c.cycle_id WHERE k.kpi_id = ?", kpiId);
			
			Date prevDeadline = null;
			if (!deadlineConfig.isEmpty()) {
				Map<String, Object> conf = deadlineConfig.get(0);
				if (conf.get("override_absolute_deadline_date") != null) {
					prevDeadline = (java.sql.Date) conf.get("override_absolute_deadline_date");
				} else {
					int offsetDays = conf.get("override_deadline_offset_days") != null ? ((Number) conf.get("override_deadline_offset_days")).intValue() : 
						(conf.get("default_deadline_offset_days") != null ? ((Number) conf.get("default_deadline_offset_days")).intValue() : 0);
					int offsetWeeks = conf.get("override_deadline_offset_weeks") != null ? ((Number) conf.get("override_deadline_offset_weeks")).intValue() : 
						(conf.get("default_deadline_offset_weeks") != null ? ((Number) conf.get("default_deadline_offset_weeks")).intValue() : 0);
					String deadlineType = conf.get("deadline_type") != null ? (String) conf.get("deadline_type") : "CALENDAR";
					prevDeadline = calculateDeadline(prevEndDate, offsetDays, offsetWeeks, deadlineType);
				}
			}

			int targetPeriodId = 0;
			boolean isHistoricalEntry = Boolean.TRUE.equals(isBackfill);

			// Step A: Check explicit period ID if provided
			if (explicitPeriodId != null && explicitPeriodId > 0) {
				List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
					"SELECT period_id FROM period_instances WHERE period_id = ?", explicitPeriodId
				);
				if (!pRows.isEmpty()) {
					targetPeriodId = explicitPeriodId;
					isHistoricalEntry = true;
				}
			}

			// Step B: Check explicit period code if provided
			if (targetPeriodId == 0 && explicitPeriodCode != null && !explicitPeriodCode.trim().isEmpty()) {
				int resolvedPid = resolveOrCreatePeriodInstanceByCode(cycleId, cycleType, explicitPeriodCode.trim());
				if (resolvedPid > 0) {
					targetPeriodId = resolvedPid;
					isHistoricalEntry = true;
				}
			}

			boolean isLocked = false;
			List<Map<String, Object>> currPeriodDetail = jdbcTemplate.queryForList("SELECT end_date FROM period_instances WHERE period_id = ?", currPeriodId);
			java.sql.Date currEndDate = !currPeriodDetail.isEmpty() ? (java.sql.Date) currPeriodDetail.get(0).get("end_date") : null;

			String saveKpiCode = !kpiRows.isEmpty() && kpiRows.get(0).get("kpi_code") != null ? kpiRows.get(0).get("kpi_code").toString().trim().toUpperCase() : "";
			boolean isSaveKpiAutomated = isAutomatedKpi(saveKpiCode, null);
			if (!isSaveKpiAutomated) {
				try {
					Integer autoCount = jdbcTemplate.queryForObject(
						"SELECT COUNT(*) FROM kpi_assignments WHERE kpi_id = ? AND update_mode = 'AUTOMATED'",
						Integer.class, kpiId
					);
					if (autoCount != null && autoCount > 0) {
						isSaveKpiAutomated = true;
					}
				} catch (Exception ignored) {}
			}

			// Step C: Fall back to cycle-based resolution if no explicit period was specified
			if (targetPeriodId == 0) {
				if (isSaveKpiAutomated) {
					// Automated KPIs use CURRENT period and are not locked
					targetPeriodId = currPeriodId;
					isLocked = false;
					try {
						jdbcTemplate.update("UPDATE kpi_assignments SET last_synced_at = GETDATE(), sync_status = 'SUCCESS' WHERE kpi_id = ?", kpiId);
					} catch (Exception ignored) {}
				} else if (currEndDate != null && refDate.before(currEndDate)) {
					// Current period is in progress; reporting applies to the finished previous period
					targetPeriodId = prevPeriodId;
					if (prevDeadline != null && refDate.after(prevDeadline)) {
						isLocked = true;
					}
				} else {
					// Current period has finished; reporting applies to current period
					targetPeriodId = currPeriodId;
					Date currDeadline = null;
					if (!deadlineConfig.isEmpty() && currEndDate != null) {
						Map<String, Object> conf = deadlineConfig.get(0);
						if (conf.get("override_absolute_deadline_date") != null) {
							currDeadline = (java.sql.Date) conf.get("override_absolute_deadline_date");
						} else {
							int offsetDays = conf.get("override_deadline_offset_days") != null ? ((Number) conf.get("override_deadline_offset_days")).intValue() : 
								(conf.get("default_deadline_offset_days") != null ? ((Number) conf.get("default_deadline_offset_days")).intValue() : 0);
							int offsetWeeks = conf.get("override_deadline_offset_weeks") != null ? ((Number) conf.get("override_deadline_offset_weeks")).intValue() : 
								(conf.get("default_deadline_offset_weeks") != null ? ((Number) conf.get("default_deadline_offset_weeks")).intValue() : 0);
							String deadlineType = conf.get("deadline_type") != null ? (String) conf.get("deadline_type") : "CALENDAR";
							currDeadline = calculateDeadline(currEndDate, offsetDays, offsetWeeks, deadlineType);
						}
					}
					if (currDeadline != null && refDate.after(currDeadline)) {
						isLocked = true;
					}
				}
			} else {
				// Targeted specific historical period: deadline lock does NOT apply to backfill
				isLocked = false;
			}

			if (isLocked && !isAdmin) {
				response.put("code", 403);
				response.put("description", "Chu kỳ báo cáo đã kết thúc và hết hạn cập nhật. Số liệu đã bị khóa.");
				return response;
			}

			String sDeptId = deptId != null ? deptId.toString() : null;
			String queryExist = "SELECT data_id, actual_value, notes, evidence_link, evidence_file_name, evidence_file_size, evidence_file_uploaded_at, is_approved "
					+ " FROM kpi_data_points "
					+ " WHERE kpi_id = ? "
					+ " AND period_id = ? AND (CAST(department_id AS VARCHAR(100)) = ? "
					+ " OR (department_id IS NULL AND ? IS NULL))";
			List<Map<String, Object>> existList = jdbcTemplate.queryForList(queryExist, kpiId, targetPeriodId, sDeptId, sDeptId);
			
			System.out.println("Exist List: " + existList);
			
			if (!existList.isEmpty()) {
				Map<String, Object> existing = existList.get(0);
				int isApproved = existing.get("is_approved") != null ? ((Number) existing.get("is_approved")).intValue() : 0;
				if (isApproved == 1 && !isAdmin) {
					response.put("code", 403);
					response.put("description", "Số liệu KPI này đã được Phê duyệt. Không thể chỉnh sửa hoặc cập nhật!");
					return response;
				}
			}
			
			int dataId;
			String changeType;
			String finalNotes = notes;
			String finalEvidenceLink = evidenceLink;
			String finalFileName = fileName;
			String finalFileSize = fileSize;
			String finalFileUploadedAt = fileName != null && !fileName.isEmpty() ? new java.text.SimpleDateFormat("yyyy-MM-dd").format(new Date()) : null;

			if (!existList.isEmpty()) {
				Map<String, Object> existing = existList.get(0);
				dataId = ((Number) existing.get("data_id")).intValue();
				
				String dbNotes = existing.get("notes") != null ? existing.get("notes").toString() : "";
				String dbEvidenceLink = existing.get("evidence_link") != null ? existing.get("evidence_link").toString() : "";
				String dbFileName = existing.get("evidence_file_name") != null ? existing.get("evidence_file_name").toString() : "";
				String dbFileSize = existing.get("evidence_file_size") != null ? existing.get("evidence_file_size").toString() : "";
				String dbFileUploadedAt = existing.get("evidence_file_uploaded_at") != null ? existing.get("evidence_file_uploaded_at").toString() : null;

				if (notes == null || notes.trim().isEmpty()) {
					finalNotes = dbNotes;
				}
				if (evidenceLink == null || evidenceLink.trim().isEmpty()) {
					finalEvidenceLink = dbEvidenceLink;
				}
				if (fileName == null || fileName.trim().isEmpty()) {
					finalFileName = dbFileName;
					finalFileSize = dbFileSize;
					finalFileUploadedAt = dbFileUploadedAt;
				}

				String updateSql = "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), updated_by = ?, notes = ?, evidence_link = ?, evidence_file_name = ?, evidence_file_size = ?, evidence_file_uploaded_at = ?, entry_source = 'MANUAL_INPUT', is_auto_locked = 1, locked_at = GETDATE(), locked_by = ? WHERE data_id = ?";
				jdbcTemplate.update(updateSql, actualValue, userId, finalNotes, finalEvidenceLink, finalFileName, finalFileSize, finalFileUploadedAt, userId, dataId);
				changeType = "UPDATE";
			} else {
				String insertSql = "INSERT INTO kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, updated_by, notes, evidence_link, evidence_file_name, evidence_file_size, evidence_file_uploaded_at, department_id, entry_source, is_auto_locked, locked_at, locked_by) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, ?, ?, ?, ?, ?, 'MANUAL_INPUT', 1, GETDATE(), ?)";
				jdbcTemplate.update(insertSql, kpiId, targetPeriodId, actualValue, userId, finalNotes, finalEvidenceLink, finalFileName, finalFileSize, finalFileUploadedAt, sDeptId, userId);
				
				dataId = jdbcTemplate.queryForObject("SELECT TOP 1 data_id FROM kpi_data_points WHERE kpi_id = ? AND period_id = ? AND (CAST(department_id AS VARCHAR(100)) = ? OR (department_id IS NULL AND ? IS NULL)) ORDER BY data_id DESC", Integer.class, kpiId, targetPeriodId, sDeptId, sDeptId);
				changeType = "CREATE";
			}

			int nextVersionNum = jdbcTemplate.queryForObject("SELECT ISNULL(MAX(version_number), 0) + 1 FROM kpi_value_versions WHERE data_id = ?", Integer.class, dataId);
			String versionSql = "INSERT INTO kpi_value_versions (data_id, actual_value, notes, evidence_link, evidence_file_name, evidence_file_size, updated_at, updated_by, change_type, version_number, department_id, entry_source, is_auto_locked) VALUES (?, ?, ?, ?, ?, ?, GETDATE(), ?, ?, ?, ?, 'MANUAL_INPUT', 1)";
			jdbcTemplate.update(versionSql, dataId, actualValue, finalNotes, finalEvidenceLink, finalFileName, finalFileSize, userId, changeType, nextVersionNum, deptId);

			try {
				if (notificationExtend != null) {
					String kpiCode = jdbcTemplate.queryForObject("SELECT kpi_code FROM kpi_definitions WHERE kpi_id = ?", String.class, kpiId);
					notificationExtend.dispatchNotification(
						"KPI_VALUE_UPDATED", "KPI", "info",
						"Cập nhật số liệu KPI: " + (kpiCode != null ? kpiCode : kpiId),
						"Số liệu thực tế (" + actualValue + ") cho KPI đã được nhập và ghi vào CSDL thành công.",
						"ALL", sDeptId, "KPI_DATA", String.valueOf(kpiId), "/dashboard", String.valueOf(userId), null
					);
				}
			} catch (Exception ex) {
				System.err.println("Notice dispatch error in saveKpiValue: " + ex.getMessage());
			}

			response.put("code", 200);
			response.put("description", "Đã cập nhật số liệu KPI và lưu hồ sơ minh chứng thành công!");
			response.put("data_id", dataId);
			response.put("period_id", targetPeriodId);
			response.put("version_number", nextVersionNum);
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Lỗi cơ sở dữ liệu: " + e.getMessage());
		}
		return response;
	}

	public JSONArray getKpiValueHistory(int kpiId, String deptId) {
		JSONArray jsa = new JSONArray();
		try {
			String safeDeptId = (deptId != null && !deptId.trim().isEmpty() && !"null".equalsIgnoreCase(deptId.trim())) ? deptId.trim() : null;
			String sql = "SELECT v.version_id, v.data_id, v.actual_value, v.notes, v.evidence_link, v.evidence_file_name, v.evidence_file_size, v.updated_at, v.change_type, v.version_number, " +
						 "COALESCE(p.fullname, u.Email, CAST(v.updated_by AS VARCHAR(100)), N'Hệ thống') as updated_by_name " +
						 "FROM kpi_value_versions v " +
						 "JOIN kpi_data_points d ON v.data_id = d.data_id " +
						 "OUTER APPLY (SELECT TOP 1 u.ID, u.Email FROM users u WHERE CAST(v.updated_by AS VARCHAR(100)) = CAST(u.ID AS VARCHAR(100)) OR u.Email = CAST(v.updated_by AS VARCHAR(100))) u " +
						 "OUTER APPLY (SELECT TOP 1 p.fullname FROM personnel p WHERE p.emailCanBo = u.Email OR p.email = u.Email OR CAST(p.id AS VARCHAR(100)) = CAST(u.ID AS VARCHAR(100))) p " +
						 "WHERE d.kpi_id = ? AND (v.department_id = ? OR (v.department_id IS NULL AND ? IS NULL) OR ? IS NULL) " +
						 "ORDER BY v.version_number DESC";
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, kpiId, safeDeptId, safeDeptId, safeDeptId);
			for (Map<String, Object> row : rows) {
				JSONObject jo = new JSONObject();
				jo.put("version_id", row.get("version_id"));
				jo.put("data_id", row.get("data_id"));
				jo.put("actual_value", row.get("actual_value"));
				jo.put("notes", row.get("notes") != null ? row.get("notes").toString() : JSONObject.NULL);
				jo.put("evidence_link", row.get("evidence_link") != null ? row.get("evidence_link").toString() : JSONObject.NULL);
				jo.put("evidence_file_name", row.get("evidence_file_name") != null ? row.get("evidence_file_name").toString() : JSONObject.NULL);
				jo.put("evidence_file_size", row.get("evidence_file_size") != null ? row.get("evidence_file_size").toString() : JSONObject.NULL);
				jo.put("updated_at", row.get("updated_at") != null ? row.get("updated_at").toString() : JSONObject.NULL);
				jo.put("change_type", row.get("change_type"));
				jo.put("version_number", row.get("version_number"));
				jo.put("updated_by_name", row.get("updated_by_name") != null ? row.get("updated_by_name").toString() : "Hệ thống");
				jsa.put(jo);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return jsa;
	}

	@Transactional
	public JSONObject approveKpiData(int kpiId, Object deptId, String userId) {
		invalidateKpisWithAssignmentsCache();
		JSONObject response = new JSONObject();
		try {
			String sDeptId = (deptId != null && !deptId.toString().trim().isEmpty() && !"null".equalsIgnoreCase(deptId.toString().trim())) 
					? deptId.toString().trim() : null;

			List<Map<String, Object>> rows = new ArrayList<>();
			if (sDeptId != null) {
				String sqlExact = "SELECT TOP 1 data_id, actual_value FROM kpi_data_points WHERE kpi_id = ? AND department_id = ? ORDER BY data_id DESC";
				rows = jdbcTemplate.queryForList(sqlExact, kpiId, sDeptId);
			}

			if (rows.isEmpty()) {
				String sqlNullDept = "SELECT TOP 1 data_id, actual_value FROM kpi_data_points WHERE kpi_id = ? AND (department_id IS NULL OR CAST(department_id AS VARCHAR(100)) = '') ORDER BY data_id DESC";
				rows = jdbcTemplate.queryForList(sqlNullDept, kpiId);
			}

			if (rows.isEmpty()) {
				String sqlAny = "SELECT TOP 1 data_id, actual_value FROM kpi_data_points WHERE kpi_id = ? ORDER BY data_id DESC";
				rows = jdbcTemplate.queryForList(sqlAny, kpiId);
			}

			if (rows.isEmpty()) {
				response.put("code", 400);
				response.put("description", "Chưa có số liệu nhập cho KPI này để phê duyệt.");
				return response;
			}
			int dataId = ((Number) rows.get(0).get("data_id")).intValue();
			Object actualVal = rows.get(0).get("actual_value");
			if (actualVal == null || actualVal.toString().trim().isEmpty()) {
				response.put("code", 400);
				response.put("description", "Chưa có số liệu nhập cho KPI này để phê duyệt.");
				return response;
			}
			String updateSql = "UPDATE kpi_data_points SET is_approved = 1, approved_by = ?, approved_at = GETDATE() WHERE data_id = ?";
			jdbcTemplate.update(updateSql, userId, dataId);

			try {
				if (notificationExtend != null) {
					notificationExtend.dispatchNotification(
						"KPI_APPROVED", "KPI", "success",
						"KPI đã được phê duyệt",
						"Số liệu báo cáo cho KPI đã được phê duyệt thành công.",
						"CHUYEN_VIEN", sDeptId, "KPI_DATA", String.valueOf(kpiId), "/kpi", userId, null
					);
				}
			} catch (Exception ex) {
				logger.warn("Could not dispatch KPI approval notification: " + ex.getMessage());
			}
			
			response.put("code", 200);
			response.put("description", "Đã phê duyệt số liệu KPI thành công!");
		} catch (Exception e) {
			logger.error("Error approving KPI data", e);
			response.put("code", 500);
			response.put("description", "Lỗi khi phê duyệt: " + e.getMessage());
		}
		return response;
	}

	@Transactional
	public JSONObject unapproveKpiData(int kpiId, Object deptId, String userId) {
		invalidateKpisWithAssignmentsCache();
		JSONObject response = new JSONObject();
		try {
			String sDeptId = (deptId != null && !deptId.toString().trim().isEmpty() && !"null".equalsIgnoreCase(deptId.toString().trim())) 
					? deptId.toString().trim() : null;

			List<Map<String, Object>> rows = new ArrayList<>();
			if (sDeptId != null) {
				String sqlExact = "SELECT TOP 1 data_id FROM kpi_data_points WHERE kpi_id = ? AND department_id = ? ORDER BY data_id DESC";
				rows = jdbcTemplate.queryForList(sqlExact, kpiId, sDeptId);
			}

			if (rows.isEmpty()) {
				String sqlNullDept = "SELECT TOP 1 data_id FROM kpi_data_points WHERE kpi_id = ? AND (department_id IS NULL OR CAST(department_id AS VARCHAR(100)) = '') ORDER BY data_id DESC";
				rows = jdbcTemplate.queryForList(sqlNullDept, kpiId);
			}

			if (rows.isEmpty()) {
				String sqlAny = "SELECT TOP 1 data_id FROM kpi_data_points WHERE kpi_id = ? ORDER BY data_id DESC";
				rows = jdbcTemplate.queryForList(sqlAny, kpiId);
			}

			if (rows.isEmpty()) {
				response.put("code", 400);
				response.put("description", "Không tìm thấy dữ liệu KPI.");
				return response;
			}
			int dataId = ((Number) rows.get(0).get("data_id")).intValue();
			Object existingApprovedBy = rows.get(0).get("approved_by");

			// Permission check: Non-admin users cannot unapprove data approved by someone else
			boolean isUserAdmin = userId != null && ("admin".equalsIgnoreCase(userId) || "1".equalsIgnoreCase(userId) || "system".equalsIgnoreCase(userId));
			if (!isUserAdmin && existingApprovedBy != null && !existingApprovedBy.toString().trim().isEmpty()) {
				String appBy = existingApprovedBy.toString().trim();
				if (!appBy.equalsIgnoreCase(userId.trim())) {
					response.put("code", 403);
					response.put("description", "Bạn chỉ được phép Hủy phê duyệt số liệu do chính mình phê duyệt.");
					return response;
				}
			}

			String updateSql = "UPDATE kpi_data_points SET is_approved = 0, approved_by = NULL, approved_at = NULL WHERE data_id = ?";
			jdbcTemplate.update(updateSql, dataId);

			response.put("code", 200);
			response.put("description", "Đã hủy phê duyệt số liệu KPI thành công!");
		} catch (Exception e) {
			logger.error("Error unapproving KPI data", e);
			response.put("code", 500);
			response.put("description", "Lỗi khi hủy phê duyệt: " + e.getMessage());
		}
		return response;
	}

	public int resolveOrCreatePeriodInstanceByCode(int cycleId, String cycleType, String periodCode) {
		if (periodCode == null || periodCode.trim().isEmpty()) return 0;
		String pCode = periodCode.trim();

		// 1. Exact match
		List<Integer> ids = jdbcTemplate.query(
			"SELECT period_id FROM period_instances WHERE cycle_id = ? AND period_code = ?",
			(rs, rowNum) -> rs.getInt("period_id"), cycleId, pCode
		);
		if (!ids.isEmpty()) return ids.get(0);

		// 2. Fuzzy match variants (e.g. 2024-2025 vs SCHOOLYEAR_2024-2025, 2024 vs ANNUAL_2024)
		String stripped = pCode.replaceAll("^(SCHOOLYEAR_|ANNUAL_|TERM_|QUARTERLY_|MONTHLY_)", "");
		List<Integer> fuzzyIds = jdbcTemplate.query(
			"SELECT period_id FROM period_instances WHERE cycle_id = ? AND (period_code LIKE ? OR period_code LIKE ?)",
			(rs, rowNum) -> rs.getInt("period_id"), cycleId, "%" + stripped, "%" + pCode + "%"
		);
		if (!fuzzyIds.isEmpty()) return fuzzyIds.get(0);

		// 3. Fallback: Parse date boundaries and insert new period_instance
		java.sql.Date startDate = null;
		java.sql.Date endDate = null;
		String normalizedCode = pCode;

		java.util.regex.Matcher mTerm = java.util.regex.Pattern.compile("(\\d{4})[-_](\\d{4})_HK(\\d)").matcher(pCode);
		java.util.regex.Matcher mSy = java.util.regex.Pattern.compile("(\\d{4})[-_](\\d{4})").matcher(pCode);
		java.util.regex.Matcher mQuarter = java.util.regex.Pattern.compile("(\\d{4})[-_]Q(\\d)").matcher(pCode);
		java.util.regex.Matcher mYear = java.util.regex.Pattern.compile("^\\D*(\\d{4})\\D*$").matcher(pCode);

		if (mTerm.find()) {
			int y1 = Integer.parseInt(mTerm.group(1));
			int y2 = Integer.parseInt(mTerm.group(2));
			int hk = Integer.parseInt(mTerm.group(3));
			normalizedCode = "TERM_" + y1 + "-" + y2 + "_HK" + hk;
			if (hk == 1) {
				startDate = java.sql.Date.valueOf(y1 + "-09-01");
				endDate = java.sql.Date.valueOf(y2 + "-01-31");
			} else if (hk == 2) {
				startDate = java.sql.Date.valueOf(y2 + "-02-01");
				endDate = java.sql.Date.valueOf(y2 + "-05-31");
			} else {
				startDate = java.sql.Date.valueOf(y2 + "-06-01");
				endDate = java.sql.Date.valueOf(y2 + "-08-31");
			}
		} else if (mSy.find()) {
			int y1 = Integer.parseInt(mSy.group(1));
			int y2 = Integer.parseInt(mSy.group(2));
			normalizedCode = "SCHOOLYEAR_" + y1 + "-" + y2;
			startDate = java.sql.Date.valueOf(y1 + "-09-01");
			endDate = java.sql.Date.valueOf(y2 + "-08-31");
		} else if (mQuarter.find()) {
			int y = Integer.parseInt(mQuarter.group(1));
			int q = Integer.parseInt(mQuarter.group(2));
			normalizedCode = "QUARTERLY_" + y + "_Q" + q;
			if (q == 1) { startDate = java.sql.Date.valueOf(y + "-01-01"); endDate = java.sql.Date.valueOf(y + "-03-31"); }
			else if (q == 2) { startDate = java.sql.Date.valueOf(y + "-04-01"); endDate = java.sql.Date.valueOf(y + "-06-30"); }
			else if (q == 3) { startDate = java.sql.Date.valueOf(y + "-07-01"); endDate = java.sql.Date.valueOf(y + "-09-30"); }
			else { startDate = java.sql.Date.valueOf(y + "-10-01"); endDate = java.sql.Date.valueOf(y + "-12-31"); }
		} else if (mYear.find()) {
			int y = Integer.parseInt(mYear.group(1));
			normalizedCode = "ANNUAL_" + y;
			startDate = java.sql.Date.valueOf(y + "-01-01");
			endDate = java.sql.Date.valueOf(y + "-12-31");
		}

		if (startDate != null && endDate != null) {
			try {
				// Prevent duplicate period_instance insertion if normalized code exists
				List<Integer> existingNormalized = jdbcTemplate.query(
					"SELECT period_id FROM period_instances WHERE cycle_id = ? AND period_code = ?",
					(rs, rowNum) -> rs.getInt("period_id"), cycleId, normalizedCode
				);
				if (!existingNormalized.isEmpty()) {
					return existingNormalized.get(0);
				}

				jdbcTemplate.update(
					"INSERT INTO period_instances (cycle_id, period_code, start_date, end_date) VALUES (?, ?, ?, ?)",
					cycleId, normalizedCode, startDate, endDate
				);
				return jdbcTemplate.queryForObject(
					"SELECT TOP 1 period_id FROM period_instances WHERE cycle_id = ? AND period_code = ? ORDER BY period_id DESC",
					Integer.class, cycleId, normalizedCode
				);
			} catch (Exception e) {
				System.err.println("Error creating period_instance: " + e.getMessage());
			}
		}

		return 0;
	}

	/**
	 * Universal safe upsert for automated KPI calculations.
	 * Respects period-level manual lock (is_auto_locked = 1).
	 * If the period was manually entered or uploaded, automated updates are ignored for that period only.
	 */
	public boolean saveOrUpdateAutomatedDataPoint(int kpiId, int periodId, Object deptId, double calculatedValue, String notes, String systemName) {
		try {
			String sDeptId = (deptId != null && !deptId.toString().trim().isEmpty() && !"null".equalsIgnoreCase(deptId.toString().trim()))
					? deptId.toString().trim() : null;

			String checkSql = "SELECT TOP 1 data_id, is_auto_locked FROM kpi_data_points WITH (NOLOCK) " +
					"WHERE kpi_id = ? AND period_id = ? AND (CAST(department_id AS VARCHAR(100)) = ? OR (department_id IS NULL AND ? IS NULL)) " +
					"ORDER BY data_id DESC";
			List<Map<String, Object>> exist = jdbcTemplate.queryForList(checkSql, kpiId, periodId, sDeptId, sDeptId);

			if (!exist.isEmpty()) {
				Map<String, Object> row = exist.get(0);
				int dataId = ((Number) row.get("data_id")).intValue();
				boolean isLocked = row.get("is_auto_locked") != null &&
						(Boolean.TRUE.equals(row.get("is_auto_locked")) || "1".equals(row.get("is_auto_locked").toString()));

				if (isLocked) {
					logger.info("Auto-sync IGNORED for KPI {} period {}: Period is locked by manual entry.", kpiId, periodId);
					return false;
				}

				String updateSql = "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), " +
						"entry_source = 'AUTOMATED_SYNC', updated_by_system = ?, notes = ? " +
						"WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)";
				int rowsUpdated = jdbcTemplate.update(updateSql, calculatedValue, systemName, notes, dataId);
				if (rowsUpdated > 0) {
					invalidateKpisWithAssignmentsCache();
				}
				return rowsUpdated > 0;
			} else {
				String insertSql = "INSERT INTO kpi_data_points (kpi_id, period_id, department_id, actual_value, " +
						"status_id, entry_source, updated_by_system, is_auto_locked, notes, updated_at) " +
						"VALUES (?, ?, ?, ?, 5, 'AUTOMATED_SYNC', ?, 0, ?, GETDATE())";
				jdbcTemplate.update(insertSql, kpiId, periodId, sDeptId, calculatedValue, systemName, notes);
				invalidateKpisWithAssignmentsCache();
				return true;
			}
		} catch (Exception e) {
			logger.error("Error in saveOrUpdateAutomatedDataPoint for KPI " + kpiId + " period " + periodId, e);
			return false;
		}
	}

	/**
	 * Unlock a specific period from manual override lock so automated updates can resume for that period.
	 */
	@Transactional
	public JSONObject unlockPeriodAutoSync(int kpiId, int periodId, Object deptId, String userId) {
		JSONObject res = new JSONObject();
		try {
			String sDeptId = (deptId != null && !deptId.toString().trim().isEmpty() && !"null".equalsIgnoreCase(deptId.toString().trim()))
					? deptId.toString().trim() : null;
			String sql = "UPDATE kpi_data_points SET is_auto_locked = 0, locked_at = NULL, locked_by = NULL, " +
					"updated_at = GETDATE(), updated_by = ? " +
					"WHERE kpi_id = ? AND period_id = ? AND (CAST(department_id AS VARCHAR(100)) = ? OR (department_id IS NULL AND ? IS NULL))";
			int affected = jdbcTemplate.update(sql, userId, kpiId, periodId, sDeptId, sDeptId);
			invalidateKpisWithAssignmentsCache();
			res.put("code", 200);
			res.put("description", "Đã mở khóa tự động cập nhật cho chu kỳ này thành công.");
			res.put("affected_rows", affected);
		} catch (Exception e) {
			logger.error("Error unlocking auto sync", e);
			res.put("code", 500);
			res.put("description", "Lỗi khi mở khóa: " + e.getMessage());
		}
		return res;
	}

	public JSONObject getKpiPeriods(int kpiId, Object deptId) {
		JSONObject response = new JSONObject();
		try {
			// 1. Fetch KPI basic info
			String kpiSql = "SELECT k.kpi_id, k.kpi_code, k.name, k.cycle, k.cycle_id, c.cycle_type, k.target, k.unit " +
							"FROM kpi_definitions k " +
							"LEFT JOIN cycle_definitions c ON k.cycle_id = c.cycle_id " +
							"WHERE k.kpi_id = ? AND (k.is_deleted = 0 OR k.is_deleted IS NULL)";
			List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(kpiSql, kpiId);
			if (kpiRows.isEmpty()) {
				response.put("code", 404);
				response.put("description", "Không tìm thấy chỉ số KPI.");
				return response;
			}
			Map<String, Object> kpi = kpiRows.get(0);
			int cycleId = kpi.get("cycle_id") != null ? ((Number) kpi.get("cycle_id")).intValue() : 7;
			String cycleType = kpi.get("cycle_type") != null ? (String) kpi.get("cycle_type") : "schoolyear";
			String kpiCode = (String) kpi.get("kpi_code");

			// 2. Determine current reporting period instance (consistent with getKpisWithAssignments)
			Date refDate = new Date();
			int currPeriodId = getOrCreatePeriodInstance(cycleId, cycleType, refDate);

			// 3. Query all period instances for this cycle, sorted newest to oldest
			String pSql = "SELECT TOP 12 period_id, period_code, start_date, end_date " +
						  "FROM period_instances WITH (NOLOCK) WHERE cycle_id = ? ORDER BY start_date DESC OPTION (MAXDOP 1)";
			List<Map<String, Object>> rawPeriods = jdbcTemplate.queryForList(pSql, cycleId);

			// 4. Query data points for this KPI (and specific dept if provided)
			String sDeptId = deptId != null && !deptId.toString().trim().isEmpty() && !"null".equalsIgnoreCase(deptId.toString().trim())
					? deptId.toString().trim() : null;
			String dpSql = "SELECT dp.data_id, dp.period_id, dp.actual_value, dp.notes, dp.evidence_link, " +
						   "dp.evidence_file_name, dp.evidence_file_size, dp.is_approved, dp.approved_by, dp.approved_at, " +
						   "dp.entry_source, dp.is_auto_locked, dp.locked_at, dp.locked_by, " +
						   "u.Email AS approved_by_name, dp.updated_at, dp.department_id " +
						   "FROM kpi_data_points dp WITH (NOLOCK) " +
						   "OUTER APPLY (SELECT TOP 1 u.Email FROM users u WITH (NOLOCK) WHERE dp.approved_by = u.ID) u " +
						   "WHERE dp.kpi_id = ? AND (CAST(dp.department_id AS VARCHAR(100)) = ? OR dp.department_id IS NULL) " +
						   "ORDER BY dp.data_id ASC OPTION (MAXDOP 1)";
			List<Map<String, Object>> dpRows = jdbcTemplate.queryForList(dpSql, kpiId, sDeptId);

			Map<Integer, Map<String, Object>> dpByPeriod = new java.util.HashMap<>();
			for (Map<String, Object> dp : dpRows) {
				if (dp.get("period_id") != null) {
					int pid = ((Number) dp.get("period_id")).intValue();
					if (!dpByPeriod.containsKey(pid)) {
						dpByPeriod.put(pid, dp);
					} else {
						Map<String, Object> existing = dpByPeriod.get(pid);
						boolean existingHasVal = existing.get("actual_value") != null;
						boolean newHasVal = dp.get("actual_value") != null;
						boolean newMatchesDept = sDeptId != null && sDeptId.equalsIgnoreCase(String.valueOf(dp.get("department_id")));
						if ((!existingHasVal && newHasVal) || (newMatchesDept && newHasVal) || (!existingHasVal && newMatchesDept)) {
							dpByPeriod.put(pid, dp);
						}
					}
				}
			}

			// Deduplicate periods by period_code (preferring instance with actual data point)
			Map<String, Map<String, Object>> dedupedPeriodMap = new java.util.LinkedHashMap<>();
			for (Map<String, Object> pRow : rawPeriods) {
				String pCode = (String) pRow.get("period_code");
				int pid = ((Number) pRow.get("period_id")).intValue();
				if (!dedupedPeriodMap.containsKey(pCode)) {
					dedupedPeriodMap.put(pCode, pRow);
				} else {
					int existingPid = ((Number) dedupedPeriodMap.get(pCode).get("period_id")).intValue();
					boolean currentHasDp = dpByPeriod.containsKey(pid);
					boolean existingHasDp = dpByPeriod.containsKey(existingPid);
					if (currentHasDp && !existingHasDp) {
						dedupedPeriodMap.put(pCode, pRow);
					}
				}
			}
			List<Map<String, Object>> periods = new ArrayList<>(dedupedPeriodMap.values());

			JSONArray jsaPeriods = new JSONArray();
			for (Map<String, Object> pRow : periods) {
				int pid = ((Number) pRow.get("period_id")).intValue();
				String pCode = (String) pRow.get("period_code");
				JSONObject joP = new JSONObject();
				joP.put("period_id", pid);
				joP.put("period_code", pCode);
				joP.put("period_name", formatPeriodDisplay(pCode));
				joP.put("start_date", pRow.get("start_date") != null ? pRow.get("start_date").toString() : "");
				joP.put("end_date", pRow.get("end_date") != null ? pRow.get("end_date").toString() : "");
				joP.put("is_current", pid == currPeriodId);

				if (dpByPeriod.containsKey(pid)) {
					Map<String, Object> dp = dpByPeriod.get(pid);
					boolean hasVal = dp.get("actual_value") != null && !dp.get("actual_value").toString().trim().isEmpty();
					joP.put("has_data", hasVal);
					joP.put("data_id", dp.get("data_id"));
					joP.put("actual_value", dp.get("actual_value") != null ? dp.get("actual_value") : JSONObject.NULL);
					joP.put("notes", dp.get("notes") != null ? dp.get("notes").toString() : "");
					joP.put("evidence_link", dp.get("evidence_link") != null ? dp.get("evidence_link").toString() : "");
					joP.put("evidence_file_name", dp.get("evidence_file_name") != null ? dp.get("evidence_file_name").toString() : "");
					joP.put("evidence_file_size", dp.get("evidence_file_size") != null ? dp.get("evidence_file_size").toString() : "");
					int isApp = dp.get("is_approved") != null ? ((Number) dp.get("is_approved")).intValue() : 0;
					joP.put("is_approved", isApp == 1);
					joP.put("approved_by_name", dp.get("approved_by_name") != null ? dp.get("approved_by_name").toString() : null);
					joP.put("updated_at", dp.get("updated_at") != null ? dp.get("updated_at").toString() : null);
					joP.put("entry_source", dp.get("entry_source") != null ? dp.get("entry_source").toString() : null);
					boolean isAutoLocked = dp.get("is_auto_locked") != null && (Boolean.TRUE.equals(dp.get("is_auto_locked")) || "1".equals(dp.get("is_auto_locked").toString()));
					joP.put("is_auto_locked", isAutoLocked);
					joP.put("locked_at", dp.get("locked_at") != null ? dp.get("locked_at").toString() : null);
					joP.put("locked_by", dp.get("locked_by") != null ? dp.get("locked_by").toString() : null);
				} else {
					joP.put("has_data", false);
					joP.put("actual_value", JSONObject.NULL);
					joP.put("is_approved", false);
					joP.put("is_auto_locked", false);
				}
				jsaPeriods.put(joP);
			}

			response.put("code", 200);
			response.put("kpi_id", kpiId);
			response.put("kpi_code", kpiCode);
			response.put("cycle_id", cycleId);
			response.put("cycle_type", cycleType);
			response.put("current_period_id", currPeriodId);
			response.put("periods", jsaPeriods);
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Lỗi lấy danh sách kỳ: " + e.getMessage());
		}
		return response;
	}

	public static String formatPeriodDisplay(String codeStr) {
		if (codeStr == null || codeStr.trim().isEmpty()) return "";
		String s = codeStr.trim();
		// Term pattern e.g. TERM_2024-2025_HK1 -> Học kỳ 1 (Năm học 2024-2025)
		java.util.regex.Matcher mTerm = java.util.regex.Pattern.compile("TERM_(\\d{4}-\\d{4})_HK(\\d)").matcher(s);
		if (mTerm.find()) {
			return "Học kỳ " + mTerm.group(2) + " (Năm học " + mTerm.group(1) + ")";
		}
		java.util.regex.Matcher mShortTerm = java.util.regex.Pattern.compile("^(\\d{4})-HK(\\d)$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
		if (mShortTerm.find()) {
			return "Học kỳ " + mShortTerm.group(2) + " năm " + mShortTerm.group(1);
		}
		// Schoolyear pattern e.g. SCHOOLYEAR_2024-2025 or 2024-2025 -> Năm học 2024-2025
		if (s.startsWith("SCHOOLYEAR_")) {
			return "Năm học " + s.substring(11);
		}
		if (s.matches("^\\d{4}-\\d{4}$")) {
			return "Năm học " + s;
		}
		// Annual pattern e.g. ANNUAL_2025 or 2025 -> Năm 2025
		if (s.startsWith("ANNUAL_")) {
			return "Năm " + s.substring(7);
		}
		if (s.matches("^\\d{4}$")) {
			return "Năm " + s;
		}
		// Monthly pattern e.g. 2026-11 or 2026-M11 -> Tháng 11/2026
		java.util.regex.Matcher mMonth = java.util.regex.Pattern.compile("^(\\d{4})-(?:M)?(\\d{1,2})$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
		if (mMonth.find()) {
			int monthNum = Integer.parseInt(mMonth.group(2));
			return String.format("Tháng %02d/%s", monthNum, mMonth.group(1));
		}
		// Quarterly pattern e.g. QUARTERLY_2025_Q1 or 2025-Q1 -> Quý 1/2025
		java.util.regex.Matcher mQ = java.util.regex.Pattern.compile("QUARTERLY_(\\d{4})_Q(\\d)").matcher(s);
		if (mQ.find()) {
			return "Quý " + mQ.group(2) + "/" + mQ.group(1);
		}
		java.util.regex.Matcher mShortQ = java.util.regex.Pattern.compile("^(\\d{4})-Q(\\d)$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
		if (mShortQ.find()) {
			return "Quý " + mShortQ.group(2) + "/" + mShortQ.group(1);
		}
		java.util.regex.Matcher mWeek = java.util.regex.Pattern.compile("^(\\d{4})-W(\\d{1,2})$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
		if (mWeek.find()) {
			return "Tuần " + mWeek.group(2) + "/" + mWeek.group(1);
		}
		return s;
	}

	public JSONObject getEntryPolicy() {
		try {
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(
				"SELECT setting_value FROM kpi_system_settings WHERE setting_key = 'kpi_entry_policy'"
			);
			if (!rows.isEmpty() && rows.get(0).get("setting_value") != null) {
				return new JSONObject((String) rows.get(0).get("setting_value"));
			}
		} catch (Exception e) {
			System.err.println("Error reading kpi_entry_policy: " + e.getMessage());
		}
		JSONObject defaultPolicy = new JSONObject();
		defaultPolicy.put("allowHistoricalBackfill", false);
		defaultPolicy.put("allowLateSubmission", true);
		defaultPolicy.put("activeCurrentPeriod", "2025-2026");
		defaultPolicy.put("requireLateReason", true);
		defaultPolicy.put("gracePeriodDays", 5);
		return defaultPolicy;
	}

	public JSONObject saveEntryPolicy(JSONObject policy, int userId) {
		JSONObject response = new JSONObject();
		try {
			String policyStr = policy.toString();
			Integer exists = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM kpi_system_settings WHERE setting_key = 'kpi_entry_policy'",
				Integer.class
			);
			if (exists != null && exists > 0) {
				jdbcTemplate.update(
					"UPDATE kpi_system_settings SET setting_value = ?, updated_at = GETDATE(), updated_by = ? WHERE setting_key = 'kpi_entry_policy'",
					policyStr, userId
				);
			} else {
				jdbcTemplate.update(
					"INSERT INTO kpi_system_settings (setting_key, setting_value, updated_at, updated_by) VALUES ('kpi_entry_policy', ?, GETDATE(), ?)",
					policyStr, userId
				);
			}
			response.put("code", 200);
			response.put("description", "Đã lưu chính sách nhập liệu và hồi tố thành công!");
			response.put("entryPolicy", policy);
		} catch (Exception e) {
			e.printStackTrace();
			response.put("code", 500);
			response.put("description", "Lỗi lưu cấu hình chính sách: " + e.getMessage());
		}
		return response;
	}

	public JSONObject getKpiReportEntries(Integer cycleId, Integer periodId, String departmentId, String status, String search) {
		return getKpiReportEntries(cycleId, periodId, departmentId, status, search, null);
	}

	public JSONObject getKpiReportEntries(Integer cycleId, Integer periodId, String departmentId, String status, String search, Boolean latestOnly) {
		JSONObject response = new JSONObject();
		try {
			StringBuilder sql = new StringBuilder();
			sql.append("SELECT ")
			   .append("  k.kpi_id, k.kpi_code, k.name AS kpi_name, k.category, k.unit, k.measurement, k.source, k.target, k.cycle, ")
			   .append("  c.cycle_id, c.cycle_type, v.vertex_name, ")
			   .append("  pi.period_id, pi.period_code, pi.start_date, pi.end_date, ")
			   .append("  dp.data_id, dp.actual_value, dp.status_id, dp.updated_at, dp.updated_by, dp.notes, ")
			   .append("  dp.evidence_link, dp.evidence_file_name, dp.evidence_file_size, dp.is_approved, dp.approved_by, dp.approved_at, ")
			   .append("  COALESCE(NULLIF(dp.department_id, ''), la.department_id) AS department_id, ")
			   .append("  COALESCE(dp_o.ten, dp_o.tenVietTat, la_o.ten, la_o.tenVietTat, N'Toàn Học viện') AS department_name, ")
			   .append("  la.update_mode, la.source_system, la.sync_frequency, la.sync_status, la.last_synced_at, ")
			   .append("  COALESCE(p_up.fullname, u_up.Email, CAST(dp.updated_by AS VARCHAR(100))) AS updated_by_name, ")
			   .append("  u_up.Email AS updated_by_email, ")
			   .append("  COALESCE(p_ap.fullname, u_ap.Email, CAST(dp.approved_by AS VARCHAR(100))) AS approved_by_name ")
			   .append("FROM kpi_definitions k WITH (NOLOCK) ")
			   .append("LEFT JOIN vertex_members vm WITH (NOLOCK) ON k.kpi_id = vm.kpi_id ")
			   .append("LEFT JOIN vertices_def v WITH (NOLOCK) ON vm.vertex_id = v.vertex_id ")
			   .append("JOIN cycle_definitions c WITH (NOLOCK) ON k.cycle_id = c.cycle_id ")
			   .append("JOIN period_instances pi WITH (NOLOCK) ON k.cycle_id = pi.cycle_id ")
			   .append("LEFT JOIN kpi_data_points dp WITH (NOLOCK) ON k.kpi_id = dp.kpi_id AND pi.period_id = dp.period_id ")
			   .append("LEFT JOIN orgs dp_o WITH (NOLOCK) ON CAST(dp.department_id AS VARCHAR(100)) = CAST(dp_o.id AS VARCHAR(100)) AND (dp_o.isDeleted = 0 OR dp_o.isDeleted IS NULL) ")
			   .append("OUTER APPLY ( ")
			   .append("  SELECT TOP 1 a.department_id, a.update_mode, a.source_system, a.sync_frequency, a.sync_status, a.last_synced_at ")
			   .append("  FROM kpi_assignments a WITH (NOLOCK) ")
			   .append("  WHERE a.kpi_id = k.kpi_id AND a.role = 'A' ")
			   .append("  ORDER BY a.assignment_id DESC ")
			   .append(") la ")
			   .append("LEFT JOIN orgs la_o WITH (NOLOCK) ON CAST(la.department_id AS VARCHAR(100)) = CAST(la_o.id AS VARCHAR(100)) AND (la_o.isDeleted = 0 OR la_o.isDeleted IS NULL) ")
			   .append("OUTER APPLY (SELECT TOP 1 u.ID, u.Email FROM users u WITH (NOLOCK) WHERE CAST(dp.updated_by AS VARCHAR(100)) = CAST(u.ID AS VARCHAR(100)) OR u.Email = CAST(dp.updated_by AS VARCHAR(100))) u_up ")
			   .append("OUTER APPLY (SELECT TOP 1 p.fullname FROM personnel p WITH (NOLOCK) WHERE (p.emailCanBo = u_up.Email OR p.email = u_up.Email OR CAST(p.id AS VARCHAR(100)) = CAST(u_up.ID AS VARCHAR(100))) AND (p.isDeleted = 0 OR p.isDeleted IS NULL)) p_up ")
			   .append("OUTER APPLY (SELECT TOP 1 u.ID, u.Email FROM users u WITH (NOLOCK) WHERE CAST(dp.approved_by AS VARCHAR(100)) = CAST(u.ID AS VARCHAR(100)) OR u.Email = CAST(dp.approved_by AS VARCHAR(100))) u_ap ")
			   .append("OUTER APPLY (SELECT TOP 1 p.fullname FROM personnel p WITH (NOLOCK) WHERE (p.emailCanBo = u_ap.Email OR p.email = u_ap.Email OR CAST(p.id AS VARCHAR(100)) = CAST(u_ap.ID AS VARCHAR(100))) AND (p.isDeleted = 0 OR p.isDeleted IS NULL)) p_ap ")
			   .append("WHERE (k.is_deleted = 0 OR k.is_deleted IS NULL) ");

			List<Object> params = new ArrayList<>();
			if (cycleId != null && cycleId > 0) {
				sql.append("AND k.cycle_id = ? ");
				params.add(cycleId);
			}
			if (periodId != null && periodId > 0) {
				sql.append("AND pi.period_id = ? ");
				params.add(periodId);
			}
			if (departmentId != null && !departmentId.trim().isEmpty() && !"all".equalsIgnoreCase(departmentId.trim())) {
				sql.append("AND (COALESCE(NULLIF(dp.department_id, ''), la.department_id) = ? OR COALESCE(dp_o.ten, la_o.ten) = ?) ");
				params.add(departmentId.trim());
				params.add(departmentId.trim());
			}
			if (status != null && !status.trim().isEmpty() && !"all".equalsIgnoreCase(status.trim())) {
				if ("approved".equalsIgnoreCase(status.trim())) {
					sql.append("AND dp.is_approved = 1 ");
				} else if ("pending".equalsIgnoreCase(status.trim())) {
					sql.append("AND (dp.is_approved = 0 OR dp.is_approved IS NULL) AND dp.actual_value IS NOT NULL ");
				} else if ("data_only".equalsIgnoreCase(status.trim())) {
					sql.append("AND dp.actual_value IS NOT NULL ");
				}
			}
			if (search != null && !search.trim().isEmpty()) {
				sql.append("AND (k.kpi_code LIKE ? OR k.name LIKE ?) ");
				String sPattern = "%" + search.trim() + "%";
				params.add(sPattern);
				params.add(sPattern);
			}

			sql.append("ORDER BY k.kpi_code ASC, pi.start_date ASC");

			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
			JSONArray entries = new JSONArray();
			for (Map<String, Object> row : rows) {
				JSONObject item = new JSONObject();
				item.put("kpi_id", row.get("kpi_id"));
				item.put("kpi_code", row.get("kpi_code") != null ? row.get("kpi_code").toString() : "");
				item.put("kpi_name", row.get("kpi_name") != null ? row.get("kpi_name").toString() : "");
				item.put("category", row.get("category") != null ? row.get("category").toString() : "");
				item.put("dimension_name", row.get("vertex_name") != null ? row.get("vertex_name").toString() : (row.get("category") != null ? row.get("category").toString() : ""));
				item.put("unit", row.get("unit") != null ? row.get("unit").toString() : "");
				item.put("measurement", row.get("measurement") != null ? row.get("measurement").toString() : "");
				item.put("source", row.get("source") != null ? row.get("source").toString() : "");

				Object targetObj = row.get("target");
				if (targetObj != null) {
					try {
						item.put("target", Double.parseDouble(targetObj.toString().trim()));
					} catch (Exception e) {
						item.put("target", targetObj.toString());
					}
				} else {
					item.put("target", JSONObject.NULL);
				}

				item.put("cycle", row.get("cycle") != null ? row.get("cycle").toString() : "");
				item.put("cycle_name", row.get("cycle") != null ? row.get("cycle").toString() : "");
				item.put("cycle_id", row.get("cycle_id"));
				item.put("cycle_type", row.get("cycle_type") != null ? row.get("cycle_type").toString() : "");

				item.put("period_id", row.get("period_id"));
				String pCode = row.get("period_code") != null ? row.get("period_code").toString() : "";
				item.put("period_code", pCode);
				item.put("period_name", formatPeriodDisplay(pCode));

				item.put("start_date", row.get("start_date") != null ? row.get("start_date").toString() : "");
				item.put("end_date", row.get("end_date") != null ? row.get("end_date").toString() : "");

				item.put("data_id", row.get("data_id") != null ? row.get("data_id") : JSONObject.NULL);
				item.put("actual_value", row.get("actual_value") != null ? row.get("actual_value") : JSONObject.NULL);
				item.put("status_id", row.get("status_id") != null ? row.get("status_id") : JSONObject.NULL);

				item.put("is_approved", row.get("is_approved") != null && ((Number) row.get("is_approved")).intValue() == 1);

				item.put("department_id", row.get("department_id") != null ? row.get("department_id").toString() : "");
				item.put("department_name", row.get("department_name") != null ? row.get("department_name").toString() : "Toàn Học viện");

				String entryKpiCode = row.get("kpi_code") != null ? row.get("kpi_code").toString().trim() : "";
				KpiSyncScheduleInfo entrySched = getKpiSyncScheduleInfo(entryKpiCode);
				String rawEntryUpdateMode = row.get("update_mode") != null ? row.get("update_mode").toString().trim() : null;
				String rawEntrySourceSystem = row.get("source_system") != null ? row.get("source_system").toString().trim() : null;
				String effEntryUpdateMode = (entrySched != null || "AUTOMATED".equalsIgnoreCase(rawEntryUpdateMode)) ? "AUTOMATED" : "MANUAL";
				String effEntrySourceSystem = entrySched != null ? entrySched.sourceSystem : ("AUTOMATED".equals(effEntryUpdateMode) ? rawEntrySourceSystem : null);
				String effEntrySourceLabel = entrySched != null ? entrySched.sourceLabel : (effEntrySourceSystem != null ? resolveSourceSystemLabel(effEntrySourceSystem) : null);

				item.put("update_mode", effEntryUpdateMode);
				item.put("source_system", effEntrySourceSystem != null ? effEntrySourceSystem : JSONObject.NULL);
				item.put("source_system_label", effEntrySourceLabel != null ? effEntrySourceLabel : JSONObject.NULL);
				item.put("sync_frequency", entrySched != null ? entrySched.frequency : (row.get("sync_frequency") != null ? row.get("sync_frequency").toString().trim() : JSONObject.NULL));
				item.put("sync_status", row.get("sync_status") != null ? row.get("sync_status").toString().trim() : JSONObject.NULL);
				item.put("last_synced_at", row.get("last_synced_at") != null ? row.get("last_synced_at").toString() : JSONObject.NULL);

				item.put("updated_by_name", row.get("updated_by_name") != null ? row.get("updated_by_name").toString() : JSONObject.NULL);
				item.put("updated_by_email", row.get("updated_by_email") != null ? row.get("updated_by_email").toString() : JSONObject.NULL);
				item.put("updated_at", row.get("updated_at") != null ? row.get("updated_at").toString() : JSONObject.NULL);
				item.put("entered_at", row.get("updated_at") != null ? row.get("updated_at").toString() : JSONObject.NULL);

				item.put("approved_by_name", row.get("approved_by_name") != null ? row.get("approved_by_name").toString() : JSONObject.NULL);
				item.put("approved_at", row.get("approved_at") != null ? row.get("approved_at").toString() : JSONObject.NULL);

				item.put("evidence_link", row.get("evidence_link") != null ? row.get("evidence_link").toString() : "");
				item.put("evidence_name", row.get("evidence_file_name") != null ? row.get("evidence_file_name").toString() : "");
				item.put("notes", row.get("notes") != null ? row.get("notes").toString() : "");

				entries.put(item);
			}

			if (Boolean.TRUE.equals(latestOnly)) {
				Map<String, JSONObject> latestMap = new HashMap<>();
				for (int i = 0; i < entries.length(); i++) {
					JSONObject item = entries.getJSONObject(i);
					String groupKey = item.optInt("kpi_id") + "_" + item.optInt("period_id");
					JSONObject existing = latestMap.get(groupKey);
					if (existing == null) {
						latestMap.put(groupKey, item);
					} else {
						boolean itemHasData = !item.isNull("actual_value") && !item.optString("actual_value", "").trim().isEmpty();
						boolean existHasData = !existing.isNull("actual_value") && !existing.optString("actual_value", "").trim().isEmpty();
						if (itemHasData && !existHasData) {
							latestMap.put(groupKey, item);
						} else if (!itemHasData && existHasData) {
							// keep existing
						} else {
							String timeItem = item.optString("updated_at", "");
							String timeExist = existing.optString("updated_at", "");
							int timeCmp = timeItem.compareTo(timeExist);
							if (timeCmp > 0) {
								latestMap.put(groupKey, item);
							} else if (timeCmp == 0) {
								int idItem = item.optInt("data_id", 0);
								int idExist = existing.optInt("data_id", 0);
								if (idItem > idExist) {
									latestMap.put(groupKey, item);
								}
							}
						}
					}
				}
				JSONArray deduplicated = new JSONArray();
				for (JSONObject jo : latestMap.values()) {
					deduplicated.put(jo);
				}
				entries = deduplicated;
			}

			response.put("code", 200);
			response.put("description", "Success");
			response.put("entries", entries);
		} catch (Exception e) {
			logger.error("Error in getKpiReportEntries: " + e.getMessage(), e);
			try {
				response.put("code", 500);
				response.put("description", e.getMessage());
				response.put("entries", new JSONArray());
			} catch (Exception ignored) {}
		}
		return response;
	}
}