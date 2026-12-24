package com.kpi;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONArray;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import com.session.SessionService;
import com.session.struct_session;
import org.springframework.web.multipart.MultipartFile;
import java.io.File;
import java.util.Date;
import java.util.List;
import java.util.Map;
import com.config.Config;

@RestController
@RequestMapping("/kpi")
public class kpiServices {

	private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(kpiServices.class);

	@Autowired
	private kpiExtend kpiExtend;

	@Autowired
	private com.notification.NotificationExtend notificationExtend;

	@Autowired
	private SessionService sessionService;

	@Autowired
	private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

	@Autowired
	private KpiN306CalculationService kpiN306CalculationService;

	@Autowired
	private KpiN303CalculationService kpiN303CalculationService;

	@Autowired
	private KpiN308CalculationService kpiN308CalculationService;

	@Autowired
	private KpiG205CalculationService kpiG205CalculationService;

	@Autowired
	private KpiG201CalculationService kpiG201CalculationService;

	@Autowired
	private KpiK605CalculationService kpiK605CalculationService;

	@Autowired
	private KpiD807CalculationService kpiD807CalculationService;

	@Autowired
	private KpiD804CalculationService kpiD804CalculationService;

	// TODO change table name departments as it does not exist in the database
	private Integer resolveKpiId(String kpiCode) {
		if (kpiCode == null || kpiCode.isEmpty())
			return null;
		try {
			return jdbcTemplate.queryForObject(
					"SELECT kpi_id FROM kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
					Integer.class, kpiCode.trim());
		} catch (Exception e) {
			logger.warn("Could not resolve kpi_id for code: " + kpiCode);
		}
		return null;
	}

	private String resolveDepartmentId(String name) {
		if (name == null || name.trim().isEmpty())
			return null;
		try {
			// Exact match on orgs table
			return jdbcTemplate.queryForObject(
					"SELECT TOP 1 id FROM orgs WHERE ten = ? AND (IsDeleted = 0 OR IsDeleted IS NULL)",
					String.class, name.trim());
		} catch (Exception e) {
			try {
				// Fuzzy match on orgs table
				return jdbcTemplate.queryForObject(
						"SELECT TOP 1 id FROM orgs WHERE ten LIKE ? AND (IsDeleted = 0 OR IsDeleted IS NULL) ORDER BY level ASC, ten ASC",
						String.class, "%" + name.trim() + "%");
			} catch (Exception ex) {
				try {
					// Try matching by abbreviation (tenVietTat)
					return jdbcTemplate.queryForObject(
							"SELECT TOP 1 id FROM orgs WHERE tenVietTat LIKE ? AND (IsDeleted = 0 OR IsDeleted IS NULL) ORDER BY level ASC",
							String.class, "%" + name.trim() + "%");
				} catch (Exception ex2) {
					logger.warn("Could not resolve department ID for name: " + name);
					return null;
				}
			}
		}
	}

	/**
	 * GET /kpi/definitions - Get all KPI definitions
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "definitions": [
	 * {
	 * "kpi_id": 4,
	 * "kpi_code": "T1.01",
	 * "kpi_name": "Tỷ lệ sinh viên nhập học/ tuyển sinh theo kế hoạch",
	 * "category": "T – Đào tạo & Người học",
	 * "unit": "%",
	 * "formula": "Số SV nhập học thực tế/ chỉ tiêu tuyển sinh × 100%",
	 * "data_source": "P. Đào tạo",
	 * "frequency": "Năm học"
	 * }
	 * ]
	 * }
	 */
	@GetMapping("/definitions")
	public String getKpiDefinitions() {
		logger.debug("-------getKpiDefinitions");
		JSONObject jout = new JSONObject();
		try {
			JSONArray definitions = kpiExtend.getKpiDefinitions();
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("definitions", definitions);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		logger.debug("RES(getKpiDefinitions):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/definitions/{kpiId} - Get specific KPI definition by ID
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "kpi_id": 4,
	 * "kpi_code": "T1.01",
	 * "kpi_name": "Tỷ lệ sinh viên nhập học/ tuyển sinh theo kế hoạch",
	 * "category": "T – Đào tạo & Người học",
	 * "unit": "%",
	 * "formula": "Số SV nhập học thực tế/ chỉ tiêu tuyển sinh × 100%",
	 * "data_source": "P. Đào tạo",
	 * "frequency": "Năm học"
	 * }
	 */
	@GetMapping("/definitions/{kpiId}")
	public String getKpiDefinitionById(@PathVariable Integer kpiId) {
		logger.debug("-------getKpiDefinitionById:" + kpiId);
		JSONObject jout = new JSONObject();
		try {
			JSONObject definition = kpiExtend.getKpiDefinitionById(kpiId);

			if (definition.length() == 0) {
				jout.put("code", 404);
				jout.put("description", "KPI not found");
			} else {
				jout.put("code", 200);
				jout.put("description", "Thành công");
				jout.put("kpi_id", definition.get("kpi_id"));
				jout.put("kpi_code", definition.get("kpi_code"));
				jout.put("kpi_name", definition.get("kpi_name"));
				jout.put("category", definition.get("category"));
				jout.put("unit", definition.get("unit"));
				jout.put("measurement", definition.get("measurement"));
				jout.put("source", definition.get("source"));
				jout.put("cycle", definition.get("cycle"));
			}
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		logger.debug("RES(getKpiDefinitionById):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/definitions/category?category=T - Get KPI definitions by category
	 * 
	 * Query Parameters:
	 * - category (optional): Filter by category
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "category": "T – Đào tạo & Người học",
	 * "definitions": [...]
	 * }
	 */
	@GetMapping("/definitions/by-category")
	public String getKpiDefinitionsByCategory(@RequestParam String category) {
		logger.debug("-------getKpiDefinitionsByCategory:" + category);
		JSONObject jout = new JSONObject();
		try {
			JSONArray definitions = kpiExtend.getKpiDefinitionsByCategory(category);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("category", category);
			jout.put("definitions", definitions);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		logger.debug("RES(getKpiDefinitionsByCategory):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/vertex-data/by-category - Get vertex data (KPI definitions,
	 * assignments,
	 * data points, and normalized values) filtered by a specific category.
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "category": "T – Đào tạo & Người học (Training)",
	 * "kpis": [...]
	 * }
	 */
	@GetMapping("/vertex-data/by-category")
	public String getVertexDataByCategory(@RequestParam String category) {
		logger.debug("-------getVertexDataByCategory:" + category);
		JSONObject jout = new JSONObject();
		try {
			JSONArray kpis = kpiExtend.getVertexDataByCategory(category);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("category", category);
			jout.put("kpis", kpis);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		logger.debug("RES(getVertexDataByCategory):" + jout.toString());
		return jout.toString();
	}

	/**
	 * POST /kpi/definition/add - Add a new KPI definition
	 * 
	 * Request JSON format:
	 * {
	 * "code": "T1.11",
	 * "name": "Tỷ lệ sinh viên hài lòng về chương trình đào tạo",
	 * "category": "T – Đào tạo & Người học (Training)",
	 * "unit": "%",
	 * "formula": "SV hài lòng/ tổng SV khảo sát × 100%",
	 * "data_source": "Khảo sát trực tuyến",
	 * "frequency": "Năm học"
	 * }
	 * 
	 * Response JSON format (Success):
	 * {
	 * "code": 201,
	 * "description": "Thành công",
	 * "kpi_id": 65,
	 * "kpi_code": "T1.11"
	 * }
	 * 
	 * Response JSON format (Conflict - code already exists):
	 * {
	 * "code": 409,
	 * "description": "KPI code already exists"
	 * }
	 * 
	 * Response JSON format (Bad Request - missing fields):
	 * {
	 * "code": 400,
	 * "description": "KPI code is required"
	 * }
	 */
	@PostMapping(value = "/definition/add", produces = "application/json;charset=UTF-8")
	public String addKpiDefinition(@RequestBody String sReq) {
		logger.debug("-------addKpiDefinition:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);

			// Extract parameters
			String code = jin.has("code") ? jin.getString("code").trim() : null;
			String name = jin.has("name") ? jin.getString("name").trim() : null;
			String category = jin.has("category") ? jin.getString("category").trim() : null;
			String unit = jin.has("unit") ? jin.getString("unit").trim() : null;
			String formula = jin.has("measurement") ? jin.getString("measurement").trim() : null;
			String dataSource = jin.has("source") ? jin.getString("source").trim() : null;
			String frequency = jin.has("cycle") ? jin.getString("cycle").trim() : null;
			String target = jin.has("target") ? String.valueOf(jin.get("target")).trim() : null;
			String targetRationale = jin.has("target_rationale") ? jin.getString("target_rationale").trim()
					: (jin.has("targetRationale") ? jin.getString("targetRationale").trim() : null);

			// Call service to add KPI definition
			JSONObject addResult = kpiExtend.addKpiDefinition(code, name, category, unit, formula, dataSource,
					frequency, target, targetRationale);

			jout.put("code", addResult.getInt("code"));
			jout.put("description", addResult.getString("description"));

			// Add kpi_id and kpi_code if present in response (on success)
			if (addResult.has("kpi_id")) {
				jout.put("kpi_id", addResult.getInt("kpi_id"));
			}
			if (addResult.has("kpi_code")) {
				jout.put("kpi_code", addResult.getString("kpi_code"));
			}

		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số?" + e + "\"}";
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 500 + ", \"description\":\"" + "Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(addKpiDefinition):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/definition/upload")
	public String uploadKpiDefinitions(
			@RequestParam("file") MultipartFile file,
			@RequestParam(value = "session_id", required = false) String sessionId) {
		logger.debug("-------uploadKpiDefinitions");
		JSONObject jout = new JSONObject();
		try {
			if (file.isEmpty()) {
				jout.put("code", 400);
				jout.put("description", "Không nhận được tệp tải lên.");
				return jout.toString();
			}

			String originalName = file.getOriginalFilename();
			if (originalName == null || (!originalName.endsWith(".xlsx") && !originalName.endsWith(".xls")
					&& !originalName.endsWith(".csv"))) {
				jout.put("code", 400);
				jout.put("description", "Vui lòng tải lên tệp Excel (.xlsx, .xls) hoặc CSV.");
				return jout.toString();
			}

			String assignedBy = "10000000";
			if (sessionId != null && !sessionId.trim().isEmpty()) {
				struct_session sst = sessionService.getSessionInfo(sessionId.trim());
				if (sst != null) {
					assignedBy = String.valueOf(sst.UserID);
				}
			}

			// We will parse the file using Apache POI
			int successCount = 0;
			int errorCount = 0;
			JSONArray errors = new JSONArray();

			try (java.io.InputStream is = file.getInputStream()) {
				org.apache.poi.ss.usermodel.Workbook workbook = null;
				try {
					workbook = org.apache.poi.ss.usermodel.WorkbookFactory.create(is);
					org.apache.poi.ss.usermodel.Sheet sheet = workbook.getSheetAt(0);

					// Assuming Row 0 is header: kpi_code, name, measurement, unit, source, cycle,
					// category, target_value, deparment in charge, approve body
					for (int i = 1; i <= sheet.getLastRowNum(); i++) {
						org.apache.poi.ss.usermodel.Row row = sheet.getRow(i);
						if (row == null)
							continue;

						org.apache.poi.ss.usermodel.DataFormatter formatter = new org.apache.poi.ss.usermodel.DataFormatter();
						String code = formatter.formatCellValue(row.getCell(0));
						if (code == null || code.trim().isEmpty())
							continue;

						String name = formatter.formatCellValue(row.getCell(1));
						String measurement = formatter.formatCellValue(row.getCell(2));
						String unit = formatter.formatCellValue(row.getCell(3));
						String source = formatter.formatCellValue(row.getCell(4));
						String cycle = formatter.formatCellValue(row.getCell(5));
						String category = formatter.formatCellValue(row.getCell(6));
						String target = formatter.formatCellValue(row.getCell(7));
						String departmentInCharge = formatter.formatCellValue(row.getCell(8));
						String approveBody = formatter.formatCellValue(row.getCell(9));

						JSONObject addResult = kpiExtend.addKpiDefinition(code, name, category, unit, measurement,
								source, cycle, target);
						if (addResult.getInt("code") == 201) {
							successCount++;
							Integer kpiId = addResult.getInt("kpi_id");
							// Assignments
							if (departmentInCharge != null && !departmentInCharge.trim().isEmpty()) {
								String deptId = resolveDepartmentId(departmentInCharge);
								if (deptId != null) {
									kpiExtend.saveAssignment(kpiId, deptId, "A", assignedBy);
								}
							}
							if (approveBody != null && !approveBody.trim().isEmpty()) {
								String deptId = resolveDepartmentId(approveBody);
								if (deptId != null) {
									kpiExtend.saveAssignment(kpiId, deptId, "B", assignedBy);
								}
							}
						} else {
							errorCount++;
							JSONObject err = new JSONObject();
							err.put("row", i + 1);
							err.put("kpi_code", code);
							err.put("description", addResult.getString("description"));
							errors.put(err);
						}
					}
				} finally {
					if (workbook != null)
						workbook.close();
				}
			}

			jout.put("code", 200);
			jout.put("description", "Tải lên thành công.");
			jout.put("success_count", successCount);
			jout.put("error_count", errorCount);
			jout.put("errors", errors);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			try {
				jout.put("code", 500);
				jout.put("description", "Lỗi tải tệp: " + e.getMessage());
			} catch (Exception ignored) {
			}
		}
		logger.debug("RES(uploadKpiDefinitions):" + jout.toString());
		return jout.toString();
	}

	/**
	 * DELETE /kpi/definition/{kpiId} - Delete (soft-delete) a KPI definition
	 * 
	 * Path Parameters:
	 * - kpiId: The ID of the KPI to delete
	 * 
	 * Response JSON format (Success):
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "kpi_id": 65
	 * }
	 * 
	 * Response JSON format (Not Found):
	 * {
	 * "code": 404,
	 * "description": "KPI not found or already deleted"
	 * }
	 * 
	 * Response JSON format (Bad Request):
	 * {
	 * "code": 400,
	 * "description": "KPI ID is required and must be greater than 0"
	 * }
	 */
	@DeleteMapping("/definition/{kpiId}")
	public String deleteKpiDefinition(@PathVariable Integer kpiId) {
		logger.debug("-------deleteKpiDefinition:" + kpiId);
		JSONObject jout = new JSONObject();
		try {
			// Call service to delete KPI definition
			JSONObject deleteResult = kpiExtend.deleteKpiDefinition(kpiId);

			jout.put("code", deleteResult.getInt("code"));
			jout.put("description", deleteResult.getString("description"));

			// Add kpi_id if present in response
			if (deleteResult.has("kpi_id")) {
				jout.put("kpi_id", deleteResult.getInt("kpi_id"));
			}

		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 500 + ", \"description\":\"" + "Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(deleteKpiDefinition):" + jout.toString());
		return jout.toString();
	}

	@PostMapping(value = "/definition/edit", produces = "application/json;charset=UTF-8")
	public String editKpiDefinition(@RequestBody String sReq) {
		logger.debug("-------editKpiDefinition:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);

			// Extract parameters
			int kpiId = jin.has("kpi_id") ? jin.getInt("kpi_id") : 0;
			String code = jin.has("code") ? jin.getString("code").trim()
					: (jin.has("kpi_code") ? jin.getString("kpi_code").trim() : null);
			String name = jin.has("name") ? jin.getString("name").trim()
					: (jin.has("kpi_name") ? jin.getString("kpi_name").trim() : null);
			String category = jin.has("category") ? jin.getString("category").trim()
					: (jin.has("category_code") ? jin.getString("category_code").trim() : null);
			String unit = jin.has("unit") ? jin.getString("unit").trim() : null;
			String formula = jin.has("formula") ? jin.getString("formula").trim()
					: (jin.has("measurement") ? jin.getString("measurement").trim() : null);
			String dataSource = jin.has("data_source") ? jin.getString("data_source").trim()
					: (jin.has("source") ? jin.getString("source").trim() : null);
			String frequency = jin.has("frequency") ? jin.getString("frequency").trim()
					: (jin.has("cycle") ? jin.getString("cycle").trim() : null);
			String target = jin.has("target") ? jin.getString("target").trim() : null;
			String targetRationale = jin.has("target_rationale") ? jin.getString("target_rationale").trim()
					: (jin.has("targetRationale") ? jin.getString("targetRationale").trim() : null);
			String description = jin.has("description") ? jin.getString("description").trim() : null;
			String modifiedBy = jin.has("modified_by") ? jin.getString("modified_by").trim()
					: (jin.has("user_email") ? jin.getString("user_email").trim() : "Admin");

			// Call service to update KPI definition with change auditing
			JSONObject editResult = kpiExtend.editKpiDefinition(kpiId, code, name, category, unit, formula, dataSource,
					frequency, target, targetRationale, description, modifiedBy);

			jout.put("code", editResult.getInt("code"));
			jout.put("description", editResult.getString("description"));
			if (editResult.has("changed_fields_count")) {
				jout.put("changed_fields_count", editResult.getInt("changed_fields_count"));
			}

		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e + "\"}";
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 500 + ", \"description\":\"" + "Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(editKpiDefinition):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/definition/history/{kpiId} or GET /kpi/definition/history
	 */
	@GetMapping(value = { "/definition/history/{kpiId}",
			"/definition/history" }, produces = "application/json;charset=UTF-8")
	public String getKpiDefinitionHistory(@PathVariable(required = false) Integer kpiId,
			@RequestParam(required = false) Integer kpi_id,
			@RequestParam(required = false) String code,
			@RequestParam(required = false) String kpi_code) {
		int targetKpiId = kpiId != null ? kpiId : (kpi_id != null ? kpi_id : 0);
		String targetCode = (code != null && !code.trim().isEmpty()) ? code.trim()
				: ((kpi_code != null && !kpi_code.trim().isEmpty()) ? kpi_code.trim() : null);
		logger.debug("-------getKpiDefinitionHistory for kpiId: " + targetKpiId + ", code: " + targetCode);
		JSONObject jout = new JSONObject();
		try {
			JSONArray history = kpiExtend.getKpiDefinitionHistory(targetKpiId, targetCode);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("history", history);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi lấy lịch sử chỉnh sửa KPI: " + e.getMessage());
		}
		return jout.toString();
	}

	/**
	 * POST /kpi/assign - Save a KPI assignment to database
	 * 
	 * Request JSON format:
	 * {
	 * "session_id": "user_session_id",
	 * "kpi_id": 1,
	 * "department_id": 5,
	 * "role": "A"
	 * }
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "assignment_id": 123
	 * }
	 */
	@PostMapping("/assign")
	public String assignKpi(@RequestBody String sReq) {
		logger.debug("-------assignKpi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);

			// Validate session
			/*
			 * String session_id = jin.getString("session_id");
			 * struct_session sst = sessionService.getSessionInfo(session_id);
			 * if (sst == null) {
			 * return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" +
			 * "\"}";
			 * }
			 */

			// Extract parameters
			JSONArray jsAssignments = jin.has("data") ? jin.getJSONArray("data") : null;
			if (jsAssignments == null || jsAssignments.length() == 0) {
				return "{\"code\":" + 400 + ", \"description\":\"" + "Dữ liệu phân công KPI không hợp lệ" + "\"}";
			}

			Map<String, java.util.Set<String>> approverToKpis = new java.util.LinkedHashMap<>();
			Map<String, java.util.Set<String>> deptToKpis = new java.util.LinkedHashMap<>();

			logger.debug("Received " + jsAssignments.length() + " assignments to save.");
			logger.debug(jsAssignments.toString());
			for (int i = 0; i < jsAssignments.length(); i++) {
				JSONObject assignment = jsAssignments.getJSONObject(i);

				logger.debug(assignment.toString());

				Integer kpiId = null;
				String kpiCode = null;
				if (assignment.has("kpiCode") && !assignment.isNull("kpiCode")) {
					kpiCode = assignment.getString("kpiCode");
					kpiId = resolveKpiId(kpiCode);
				}
				if (kpiId == null && assignment.has("kpi_id")) {
					kpiId = assignment.getInt("kpi_id");
				}

				String departmentId = assignment.isNull("department_id") ? null
						: assignment.optString("department_id", null);

				String role = assignment.optString("role", "A");
				String rawAssignedBy = null;
				if (assignment.has("assigned_by") && !assignment.isNull("assigned_by"))
					rawAssignedBy = assignment.get("assigned_by").toString().trim();
				else if (assignment.has("assignedBy") && !assignment.isNull("assignedBy"))
					rawAssignedBy = assignment.get("assignedBy").toString().trim();
				String assignedBy = (rawAssignedBy == null || rawAssignedBy.isEmpty() || rawAssignedBy.equals("null"))
						? ""
						: rawAssignedBy;
				boolean hasExplicitAssignedTo = assignment.has("assigned_to") || assignment.has("assignedTo") || assignment.has("employee_id");
				String rawAssignedTo = null;
				if (assignment.has("assigned_to") && !assignment.isNull("assigned_to"))
					rawAssignedTo = assignment.get("assigned_to").toString().trim();
				else if (assignment.has("assignedTo") && !assignment.isNull("assignedTo"))
					rawAssignedTo = assignment.get("assignedTo").toString().trim();
				else if (assignment.has("employee_id") && !assignment.isNull("employee_id"))
					rawAssignedTo = assignment.get("employee_id").toString().trim();
				String assignedTo;
				if (hasExplicitAssignedTo) {
					assignedTo = (rawAssignedTo == null || rawAssignedTo.isEmpty() || rawAssignedTo.equals("null"))
							? ""
							: rawAssignedTo;
				} else {
					assignedTo = (rawAssignedTo == null || rawAssignedTo.isEmpty() || rawAssignedTo.equals("null"))
							? assignedBy
							: rawAssignedTo;
				}

				String updateMode = null;
				if (assignment.has("update_mode") && !assignment.isNull("update_mode"))
					updateMode = assignment.optString("update_mode", null);
				else if (assignment.has("updateMode") && !assignment.isNull("updateMode"))
					updateMode = assignment.optString("updateMode", null);

				String sourceSystem = null;
				if (assignment.has("source_system") && !assignment.isNull("source_system"))
					sourceSystem = assignment.optString("source_system", null);
				else if (assignment.has("sourceSystem") && !assignment.isNull("sourceSystem"))
					sourceSystem = assignment.optString("sourceSystem", null);

				String syncFrequency = null;
				if (assignment.has("sync_frequency") && !assignment.isNull("sync_frequency"))
					syncFrequency = assignment.optString("sync_frequency", null);
				else if (assignment.has("syncFrequency") && !assignment.isNull("syncFrequency"))
					syncFrequency = assignment.optString("syncFrequency", null);

				if (kpiId != null) {
					logger.debug("Saving/Deleting assignment: kpiId=" + kpiId + ", departmentId=" + departmentId
							+ ", role=" + role + ", assignedBy=" + assignedBy + ", assignedTo=" + assignedTo
							+ ", updateMode=" + updateMode + ", sourceSystem=" + sourceSystem + ", syncFrequency=" + syncFrequency);
					JSONObject saveRes = kpiExtend.saveAssignment(kpiId, departmentId, role, assignedBy, assignedTo,
							false, updateMode, sourceSystem, syncFrequency);

					if (saveRes != null && saveRes.optInt("code") == 200) {
						if (kpiCode == null || kpiCode.isBlank()) {
							try {
								kpiCode = jdbcTemplate.queryForObject(
										"SELECT kpi_code FROM kpi_definitions WHERE kpi_id = ?", String.class, kpiId);
							} catch (Exception e) {
							}
						}
						String finalCode = (kpiCode != null && !kpiCode.isBlank()) ? kpiCode : String.valueOf(kpiId);

						if ("B".equalsIgnoreCase(role)) {
							if (!assignedBy.isEmpty()) {
								approverToKpis.computeIfAbsent(assignedBy, k -> new java.util.LinkedHashSet<>())
										.add(finalCode);
							}
						} else if ("A".equalsIgnoreCase(role)) {
							if (departmentId != null && !departmentId.isBlank()) {
								deptToKpis.computeIfAbsent(departmentId, k -> new java.util.LinkedHashSet<>())
										.add(finalCode);
							}
						}
					}
				} else {
					logger.warn("Skipping assignment due to unresolved KPI ID: kpiId=" + kpiId);
				}
			}

			// Aggregate & dispatch single combined notification per approver (Role B)
			if (notificationExtend != null) {
				for (Map.Entry<String, java.util.Set<String>> entry : approverToKpis.entrySet()) {
					String approverId = entry.getKey();
					java.util.Set<String> kpiCodes = entry.getValue();
					if (kpiCodes.isEmpty())
						continue;

					try {
						String title;
						String message;
						String actionUrl;
						if (kpiCodes.size() == 1) {
							String codeStr = kpiCodes.iterator().next();
							title = "Phân công phê duyệt chỉ số KPI: " + codeStr;
							message = "Bạn đã được phân công phê duyệt chỉ số KPI '" + codeStr + "'.";
							actionUrl = "/kpi?code=" + codeStr;
						} else {
							String codesJoined = String.join(", ", kpiCodes);
							title = "Phân công phê duyệt KPI (" + kpiCodes.size() + " chỉ số)";
							message = "Bạn đã được phân công phê duyệt " + kpiCodes.size() + " chỉ số KPI: "
									+ codesJoined + ".";
							actionUrl = "/kpi";
						}

						notificationExtend.dispatchNotification(
								"KPI_ASSIGNED",
								"KPI",
								"info",
								title,
								message,
								null,
								null,
								"KPI_ASSIGNMENT",
								null,
								actionUrl,
								"SYSTEM",
								java.util.Collections.singletonList(approverId));
					} catch (Exception notifEx) {
						System.err
								.println("Error dispatching aggregated approver notification: " + notifEx.getMessage());
					}
				}

				// Aggregate & dispatch combined notification per department (Role A)
				for (Map.Entry<String, java.util.Set<String>> entry : deptToKpis.entrySet()) {
					String deptId = entry.getKey();
					java.util.Set<String> kpiCodes = entry.getValue();
					if (kpiCodes.isEmpty())
						continue;

					try {
						String title;
						String message;
						String actionUrl;
						if (kpiCodes.size() == 1) {
							String codeStr = kpiCodes.iterator().next();
							title = "Phân công chỉ số KPI: " + codeStr;
							message = "Đơn vị đã được phân công thực hiện/nhập liệu chỉ số KPI '" + codeStr + "'.";
							actionUrl = "/kpi?code=" + codeStr;
						} else {
							String codesJoined = String.join(", ", kpiCodes);
							title = "Phân công chỉ số KPI (" + kpiCodes.size() + " chỉ số)";
							message = "Đơn vị đã được phân công thực hiện/nhập liệu " + kpiCodes.size()
									+ " chỉ số KPI: " + codesJoined + ".";
							actionUrl = "/kpi";
						}

						notificationExtend.dispatchNotification(
								"KPI_ASSIGNED",
								"KPI",
								"info",
								title,
								message,
								"TRUONG_DON_VI",
								deptId,
								"KPI_ASSIGNMENT",
								null,
								actionUrl,
								"SYSTEM",
								null);
					} catch (Exception notifEx) {
						logger.warn(
								"Error dispatching aggregated department notification: " + notifEx.getMessage());
					}
				}
			}

			jout.put("code", 200);
			jout.put("description", "Thành công");
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số?" + e + "\"}";
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 500 + ", \"description\":\"" + "Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(assignKpi):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/assignments/{departmentId} - Get all KPI assignments for a
	 * department
	 * 
	 * Path Parameters:
	 * - departmentId: The ID of the department/organization
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "department_id": 5,
	 * "assignments": [
	 * {
	 * "assignment_id": 1,
	 * "kpi_id": 4,
	 * "department_id": 5,
	 * "role": "A",
	 * "assigned_date": "2026-06-10T10:30:00",
	 * "assigned_by": 1
	 * }
	 * ]
	 * }
	 */
	@GetMapping("/assignments/{departmentId}")
	public String getAssignmentsByDepartment(@PathVariable Integer departmentId) {
		logger.debug("-------getAssignmentsByDepartment:" + departmentId);
		JSONObject jout = new JSONObject();
		try {
			if (departmentId == null || departmentId <= 0) {
				jout.put("code", 400);
				jout.put("description", "Department ID is required and must be greater than 0");
				return jout.toString();
			}

			JSONArray assignments = kpiExtend.getAssignmentsByDepartment(departmentId);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("department_id", departmentId);
			jout.put("assignments", assignments);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		logger.debug("RES(getAssignmentsByDepartment):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/assignments/{departmentId}/details - Get KPI assignments for a
	 * department with KPI details
	 * 
	 * Path Parameters:
	 * - departmentId: The ID of the department/organization
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "department_id": 5,
	 * "assignments": [
	 * {
	 * "assignment_id": 1,
	 * "kpi_id": 4,
	 * "kpi_code": "T1.01",
	 * "kpi_name": "Tỷ lệ sinh viên nhập học",
	 * "category": "T – Đào tạo & Người học",
	 * "department_id": 5,
	 * "role": "A",
	 * "assigned_date": "2026-06-10T10:30:00",
	 * "assigned_by": 1
	 * }
	 * ]
	 * }
	 */
	@GetMapping("/assignments/{departmentId}/details")
	public String getAssignmentsWithDetailsByDepartment(@PathVariable Integer departmentId) {
		logger.debug("-------getAssignmentsWithDetailsByDepartment:" + departmentId);
		JSONObject jout = new JSONObject();
		try {
			if (departmentId == null || departmentId <= 0) {
				jout.put("code", 400);
				jout.put("description", "Department ID is required and must be greater than 0");
				return jout.toString();
			}

			JSONArray assignments = kpiExtend.getAssignmentsWithDetailsForDepartment(departmentId);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("department_id", departmentId);
			jout.put("assignments", assignments);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		logger.debug("RES(getAssignmentsWithDetailsByDepartment):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/definitions/with-assignments - Get all KPIs with their assignments
	 * and data points.
	 * If a KPI has no assignments, it is marked as unassigned.
	 * 
	 * Response JSON format:
	 * {
	 * "code": 200,
	 * "description": "Thành công",
	 * "kpis": [
	 * {
	 * "kpi_id": 5,
	 * "kpi_code": "T1.02",
	 * "kpi_name": "Tỷ lệ duy trì sinh viên qua các năm học",
	 * "category": "T – Đào tạo & Người học",
	 * "unit": "%",
	 * "measurement": "...",
	 * "source": "...",
	 * "cycle": "...",
	 * "assignment_status": "assigned",
	 * "assignments": [
	 * {
	 * "assignment_id": 4,
	 * "department_id": 1,
	 * "role": "A",
	 * "assigned_date": "2026-06-10 11:25:46.337",
	 * "assigned_by": 10000000
	 * }
	 * ],
	 * "data_points": [
	 * {
	 * "data_id": 12,
	 * "period": "2025-2026",
	 * "target_value": 95.0,
	 * "actual_value": 94.2,
	 * "status": "Completed",
	 * "updated_at": "2026-06-10 12:00:00"
	 * }
	 * ]
	 * }
	 * ]
	 * }
	 */
	@GetMapping({ "/definitions/with-assignments", "/with-assignments" })
	public String getKpiDefinitionsWithAssignments() {
		logger.debug("-------getKpiDefinitionsWithAssignments");
		JSONObject jout = new JSONObject();
		try {
			JSONArray kpis = kpiExtend.getKpisWithAssignments();
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("kpis", kpis);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Server error: " + e.getMessage());
		}
		// System.out.println("RES(getKpiDefinitionsWithAssignments): code=200, count="
		// + (kpis != null ? kpis.length() : 0));
		return jout.toString();
	}

	@PostMapping("/update-weights")
	public String updateKpiWeights(@RequestBody String sReq) {
		logger.debug("-------updateKpiWeights:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			JSONArray weightsArray = jin.getJSONArray("weights");

			JSONObject result = kpiExtend.updateKpiWeights(weightsArray);
			jout.put("code", result.getInt("code"));
			jout.put("description", result.getString("description"));
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\": 400, \"description\": \"JSON error: Invalid payload format.\"}";
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\": 500, \"description\": \"Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(updateKpiWeights):" + jout.toString());
		return jout.toString();
	}

	@GetMapping("/deadlines/config")
	public String getDeadlinesConfig() {
		logger.debug("-------getDeadlinesConfig");
		JSONObject result = kpiExtend.getDeadlinesConfig();
		logger.debug("RES(getDeadlinesConfig):" + result.toString());
		return result.toString();
	}

	@PostMapping("/deadlines/save-defaults")
	public String saveCycleDefaults(@RequestBody String sReq) {
		logger.debug("-------saveCycleDefaults:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			JSONArray cycles = jin.getJSONArray("cycles");
			JSONObject result = kpiExtend.saveCycleDefaults(cycles);
			jout.put("code", result.getInt("code"));
			jout.put("description", result.getString("description"));
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\": 400, \"description\": \"JSON error: Invalid payload format.\"}";
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\": 500, \"description\": \"Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(saveCycleDefaults):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/deadlines/save-kpi-override")
	public String saveKpiDeadlineOverride(@RequestBody String sReq) {
		logger.debug("-------saveKpiDeadlineOverride:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			int kpiId = jin.getInt("kpi_id");
			Boolean hasOverride = jin.getBoolean("has_override");
			Integer offsetDays = jin.has("override_deadline_offset_days")
					&& !jin.isNull("override_deadline_offset_days") ? jin.getInt("override_deadline_offset_days") : 0;
			Integer offsetWeeks = jin.has("override_deadline_offset_weeks")
					&& !jin.isNull("override_deadline_offset_weeks") ? jin.getInt("override_deadline_offset_weeks") : 0;
			String absoluteDate = jin.has("override_absolute_deadline_date")
					&& !jin.isNull("override_absolute_deadline_date") ? jin.getString("override_absolute_deadline_date")
							: null;

			JSONObject result = kpiExtend.saveKpiDeadlineOverride(kpiId, hasOverride, offsetDays, offsetWeeks,
					absoluteDate);
			jout.put("code", result.getInt("code"));
			jout.put("description", result.getString("description"));
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\": 400, \"description\": \"JSON error: Invalid payload format.\"}";
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			return "{\"code\": 500, \"description\": \"Server error: " + e.getMessage() + "\"}";
		}
		logger.debug("RES(saveKpiDeadlineOverride):" + jout.toString());
		return jout.toString();
	}

	@GetMapping("/{id}/periods")
	public String getKpiPeriods(@PathVariable("id") int kpiId,
			@RequestParam(value = "department_id", required = false) String deptId) {
		logger.debug("-------getKpiPeriods: kpiId=" + kpiId + ", deptId=" + deptId);
		JSONObject result = kpiExtend.getKpiPeriods(kpiId, deptId);
		return result.toString();
	}

	@GetMapping("/entry-policy")
	public String getEntryPolicy() {
		logger.debug("-------getEntryPolicy");
		JSONObject policy = kpiExtend.getEntryPolicy();
		JSONObject jout = new JSONObject();
		jout.put("code", 200);
		jout.put("entryPolicy", policy);
		return jout.toString();
	}

	@PostMapping("/entry-policy/save")
	public String saveEntryPolicy(@RequestBody String sReq) {
		logger.debug("-------saveEntryPolicy: " + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String sessionId = jin.optString("session_id", "");
			struct_session sst = sessionService.getSessionInfo(sessionId);
			if (sst == null) {
				jout.put("code", 401);
				jout.put("description", "Phiên đăng nhập hết hạn hoặc không hợp lệ. Vui lòng đăng nhập lại.");
				return jout.toString();
			}

			// Verify admin privilege
			boolean isAdmin = "demo-session".equalsIgnoreCase(sessionId) || "demo".equalsIgnoreCase(sessionId);
			try {
				List<Map<String, Object>> userRows = jdbcTemplate
						.queryForList("SELECT IsAdmin, Email FROM users WHERE ID = ?", sst.sUserId);
				if (!userRows.isEmpty()) {
					Map<String, Object> uRow = userRows.get(0);
					int adminVal = uRow.get("IsAdmin") != null ? ((Number) uRow.get("IsAdmin")).intValue() : 0;
					String email = uRow.get("Email") != null ? uRow.get("Email").toString() : "";
					if (adminVal == 1 || "admin@ptit.edu.vn".equalsIgnoreCase(email)
							|| "sonhx@ptit.edu.vn".equalsIgnoreCase(email)) {
						isAdmin = true;
					}
				}
			} catch (Exception ex) {
				logger.error("Unexpected error", ex);
			}

			if (!isAdmin) {
				jout.put("code", 403);
				jout.put("description", "Chỉ quản trị viên (Admin) mới có quyền thay đổi chính sách Hồi tố & Khóa sổ.");
				return jout.toString();
			}

			JSONObject policyData = jin.has("entry_policy") ? jin.getJSONObject("entry_policy") : jin;
			JSONObject result = kpiExtend.saveEntryPolicy(policyData, sst.UserID);
			return result.toString();
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi lưu cấu hình chính sách: " + e.getMessage());
			return jout.toString();
		}
	}

	@PostMapping("/upload-evidence")
	public String uploadEvidence(
			@RequestParam("file") MultipartFile file,
			@RequestParam("session_id") String sessionId,
			@RequestParam("kpi_code") String kpiCode) {
		logger.debug("-------uploadEvidence:" + kpiCode);
		JSONObject jout = new JSONObject();
		try {
			struct_session sst = sessionService.getSessionInfo(sessionId);
			if (sst == null) {
				jout.put("code", 401);
				jout.put("description", "Phiên đăng nhập hết hạn hoặc không hợp lệ. Vui lòng đăng nhập lại.");
				return jout.toString();
			}

			if (file.isEmpty()) {
				jout.put("code", 400);
				jout.put("description", "Không nhận được tệp tải lên.");
				return jout.toString();
			}

			String originalName = file.getOriginalFilename();
			if (originalName != null) {
				try {
					byte[] isoBytes = originalName.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
					String utf8Decoded = new String(isoBytes, java.nio.charset.StandardCharsets.UTF_8);
					if (!utf8Decoded.contains("\uFFFD") && !utf8Decoded.contains("ï¿½") && utf8Decoded.length() > 0) {
						originalName = utf8Decoded;
					}
				} catch (Exception e) {
				}
			}

			String safeKpiCode = kpiCode.replaceAll("[^a-zA-Z0-9_-]", "");
			String uploadDir = Config.homeDir + "/kpi/evidence/" + safeKpiCode;
			File destFolder = new File(uploadDir);
			if (!destFolder.exists()) {
				destFolder.mkdirs();
			}

			File destFile = new File(destFolder, originalName);
			file.transferTo(destFile);

			String virtualUrl = "/kpi/evidence/" + safeKpiCode + "/" + originalName;
			long bytes = file.getSize();
			String formattedSize;
			if (bytes >= 1024 * 1024) {
				formattedSize = String.format("%.1f MB", (double) bytes / (1024 * 1024));
			} else {
				formattedSize = String.format("%.1f KB", (double) bytes / 1024);
			}

			jout.put("code", 200);
			jout.put("description", "Tải tệp minh chứng thành công");
			jout.put("file_url", virtualUrl);
			jout.put("file_name", originalName);
			jout.put("file_size", formattedSize);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi tải tệp: " + e.getMessage());
		}
		logger.debug("RES(uploadEvidence):" + jout.toString());
		return jout.toString();
	}

	@GetMapping("/evidence/{kpiCode:.+}/{fileName:.+}")
	public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> getEvidenceFile(
			@PathVariable("kpiCode") String kpiCode,
			@PathVariable("fileName") String fileName) {
		try {
			String safeKpiCode = kpiCode.replaceAll("[^a-zA-Z0-9_-]", "");
			String decodedFileName = java.net.URLDecoder.decode(fileName, "UTF-8");
			File file = new File(Config.homeDir + "/kpi/evidence/" + safeKpiCode + "/" + decodedFileName);
			if (!file.exists()) {
				file = new File(Config.homeDir + "/kpi/evidence/" + safeKpiCode + "/" + fileName);
			}
			if (!file.exists()) {
				return org.springframework.http.ResponseEntity.notFound().build();
			}
			org.springframework.core.io.Resource resource = new org.springframework.core.io.FileSystemResource(file);
			String contentType = java.nio.file.Files.probeContentType(file.toPath());
			if (contentType == null) {
				contentType = "application/octet-stream";
			}
			String encodedHeaderName = java.net.URLEncoder.encode(file.getName(), "UTF-8").replace("+", "%20");
			String contentDisposition = "inline; filename=\"" + file.getName().replaceAll("[^a-zA-Z0-9._-]", "_")
					+ "\"; filename*=UTF-8''" + encodedHeaderName;

			return org.springframework.http.ResponseEntity.ok()
					.contentType(org.springframework.http.MediaType.parseMediaType(contentType))
					.header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, contentDisposition)
					.body(resource);
		} catch (Exception e) {
			return org.springframework.http.ResponseEntity.status(500).build();
		}
	}

	@PostMapping("/value/save")
	public String saveKpiValue(@RequestBody String sReq) {
		logger.debug("-------saveKpiValue:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String sessionId = jin.getString("session_id");
			int kpiId = jin.getInt("kpi_id");
			String deptId = jin.has("department_id") && !jin.isNull("department_id")
					? jin.get("department_id").toString()
					: null;
			double actualValue = jin.getDouble("actual_value");
			String notes = jin.has("notes") && !jin.isNull("notes") ? jin.getString("notes") : "";
			String evidenceLink = jin.has("evidence_link") && !jin.isNull("evidence_link")
					? jin.getString("evidence_link")
					: "";
			String fileName = jin.has("evidence_file_name") && !jin.isNull("evidence_file_name")
					? jin.getString("evidence_file_name")
					: "";
			String fileSize = jin.has("evidence_file_size") && !jin.isNull("evidence_file_size")
					? jin.getString("evidence_file_size")
					: "";

			String testDateStr = jin.has("test_date") && !jin.isNull("test_date") ? jin.getString("test_date") : null;
			Date referenceDate = null;
			if (testDateStr != null && !testDateStr.trim().isEmpty()) {
				try {
					referenceDate = new java.text.SimpleDateFormat("yyyy-MM-dd").parse(testDateStr.trim());
				} catch (Exception ex) {
					logger.warn("Invalid test_date format: " + testDateStr);
				}
			}

			struct_session sst = sessionService.getSessionInfo(sessionId);
			if (sst == null) {
				jout.put("code", 401);
				jout.put("description", "Phiên đăng nhập hết hạn hoặc không hợp lệ. Vui lòng đăng nhập lại.");
				return jout.toString();
			}

			// Check admin status
			boolean isAdmin = false;
			try {
				List<Map<String, Object>> userRows = jdbcTemplate
						.queryForList("SELECT IsAdmin, Email FROM users WHERE ID = ?", sst.sUserId);
				if (!userRows.isEmpty()) {
					Map<String, Object> uRow = userRows.get(0);
					int adminVal = uRow.get("IsAdmin") != null ? ((Number) uRow.get("IsAdmin")).intValue() : 0;
					String email = uRow.get("Email") != null ? uRow.get("Email").toString() : "";
					if (adminVal == 1 || "admin@ptit.edu.vn".equalsIgnoreCase(email)) {
						isAdmin = true;
					}
				}
			} catch (Exception ex) {
				logger.error("Unexpected error", ex);
			}

			Integer explicitPeriodId = jin.has("period_id") && !jin.isNull("period_id") ? jin.getInt("period_id")
					: null;
			String explicitPeriodCode = jin.has("period_code") && !jin.isNull("period_code")
					? jin.getString("period_code")
					: (jin.has("period") && !jin.isNull("period") ? jin.getString("period") : null);
			boolean isBackfill = jin.has("is_backfill") && !jin.isNull("is_backfill") && jin.getBoolean("is_backfill");

			logger.debug(
					"-------chkpnt #1:" + kpiId + ", dept:" + deptId + ", value:" + actualValue + ", notes:" + notes
							+ ", evidenceLink:" + evidenceLink + ", fileName:" + fileName + ", fileSize:" + fileSize
							+ ", userId:" + sst.UserID + ", isAdmin:" + isAdmin + ", referenceDate:" + referenceDate
							+ ", explicitPeriodId:" + explicitPeriodId + ", explicitPeriodCode:" + explicitPeriodCode
							+ ", isBackfill:" + isBackfill);

			JSONObject result = kpiExtend.saveKpiValue(kpiId, deptId, actualValue, notes, evidenceLink, fileName,
					fileSize, sst.UserID, isAdmin, referenceDate, explicitPeriodId, explicitPeriodCode, isBackfill);
			logger.debug("-------chkpnt #2: result=" + result.toString());

			jout.put("code", result.getInt("code"));
			jout.put("description", result.getString("description"));
			if (result.has("data_id"))
				jout.put("data_id", result.get("data_id"));
			if (result.has("period_id"))
				jout.put("period_id", result.get("period_id"));
			if (result.has("version_number"))
				jout.put("version_number", result.get("version_number"));
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			jout.put("code", 400);
			jout.put("description", "Lỗi định dạng dữ liệu (JSON error): " + e.getMessage());
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi máy chủ: " + e.getMessage());
		}
		logger.debug("RES(saveKpiValue):" + jout.toString());
		return jout.toString();
	}

	/**
	 * Get KPI value history
	 * 
	 * @param kpiCode      KPI code
	 * @param departmentId Department ID
	 * @return KPI value history
	 */
	@GetMapping("/value/history")
	public String getKpiValueHistory(
			@RequestParam("kpi_code") String kpiCode,
			@RequestParam(value = "department_id", required = false) String departmentId) {
		logger.debug("-------getKpiValueHistory:" + kpiCode + ", dept:" + departmentId);
		JSONObject jout = new JSONObject();
		try {
			Integer kpiId = resolveKpiId(kpiCode);
			if (kpiId == null) {
				jout.put("code", 404);
				jout.put("description", "Không tìm thấy chỉ số KPI.");
				return jout.toString();
			}

			JSONArray history = kpiExtend.getKpiValueHistory(kpiId, departmentId);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("history", history);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi máy chủ: " + e.getMessage());
		}
		logger.debug("RES(getKpiValueHistory):" + jout.toString());
		return jout.toString();
	}

	/**
	 * GET /kpi/report/entries - Aggregated report of KPI entries across cycles for
	 * Admin
	 */
	@GetMapping("/report/entries")
	public String getKpiReportEntries(
			@RequestParam(value = "cycle_id", required = false) Integer cycleId,
			@RequestParam(value = "period_id", required = false) Integer periodId,
			@RequestParam(value = "department_id", required = false) String departmentId,
			@RequestParam(value = "status", required = false) String status,
			@RequestParam(value = "search", required = false) String search,
			@RequestParam(value = "latest_only", required = false) Boolean latestOnly) {
		logger.debug("-------getKpiReportEntries: cycleId=" + cycleId + ", periodId=" + periodId + ", deptId="
				+ departmentId + ", status=" + status + ", search=" + search + ", latestOnly=" + latestOnly);
		JSONObject result = kpiExtend.getKpiReportEntries(cycleId, periodId, departmentId, status, search, latestOnly);
		return result.toString();
	}

	private void onKpiSyncCompleted(String kpiCode) {
		try {
			String safeCode = kpiCode != null ? kpiCode.replace("'", "''") : "";
			jdbcTemplate.execute(
					"SET QUOTED_IDENTIFIER ON; UPDATE kpi_assignments SET last_synced_at = GETDATE(), sync_status = 'SUCCESS' WHERE kpi_id = (SELECT TOP 1 kpi_id FROM kpi_definitions WHERE kpi_code = '"
							+ safeCode + "' AND (is_deleted = 0 OR is_deleted IS NULL));");
		} catch (Exception e) {
			logger.warn("Error updating kpi_assignments last_synced_at for " + kpiCode + ": " + e.getMessage());
		}
		try {
			kpiExtend.invalidateKpisWithAssignmentsCache();
		} catch (Exception ignored) {
		}
	}

	/**
	 * POST / GET /kpi/calculate/n306 - Manually trigger calculation for KPI N3.06
	 */
	@RequestMapping(value = { "/calculate/n306", "/calculate-n306" })
	public String calculateN306() {
		logger.debug("-------calculateN306 requested");
		JSONObject result = kpiN306CalculationService.calculateAndSaveN306(null);
		onKpiSyncCompleted("N3.06");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/n308 - Manually trigger calculation for KPI N3.08
	 */
	@RequestMapping(value = { "/calculate/n308", "/calculate-n308" })
	public String calculateN308() {
		logger.debug("-------calculateN308 requested");
		JSONObject result = kpiN308CalculationService.calculateAndSaveN308(null);
		onKpiSyncCompleted("N3.08");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/g205 - Manually trigger calculation for KPI G2.05
	 */
	@RequestMapping(value = { "/calculate/g205", "/calculate-g205", "/calculate/g2.05" })
	public String calculateG205() {
		logger.debug("-------calculateG205 requested");
		JSONObject result = kpiG205CalculationService.calculateAndSaveG205(null);
		onKpiSyncCompleted("G2.05");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/n303 - Manually trigger calculation for KPI N3.03
	 */
	@RequestMapping(value = { "/calculate/n303", "/calculate-n303", "/calculate/n3.03" })
	public String calculateN303() {
		logger.debug("-------calculateN303 requested");
		JSONObject result = kpiN303CalculationService.calculateAndSaveN303(null);
		onKpiSyncCompleted("N3.03");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/g201 - Manually trigger calculation for KPI G2.01
	 */
	@RequestMapping(value = { "/calculate/g201", "/calculate-g201", "/calculate/g2.01" })
	public String calculateG201() {
		logger.debug("-------calculateG201 requested");
		JSONObject result = kpiG201CalculationService.calculateAndSaveG201(null);
		onKpiSyncCompleted("G2.01");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/k605 - Manually trigger calculation for KPI K6.05
	 */
	@RequestMapping(value = { "/calculate/k605", "/calculate-k605", "/calculate/k6.05" })
	public String calculateK605() {
		logger.debug("-------calculateK605 requested");
		JSONObject result = kpiK605CalculationService.calculateAndSaveK605(null);
		onKpiSyncCompleted("K6.05");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/d807 - Manually trigger calculation for KPI D8.07
	 */
	@RequestMapping(value = { "/calculate/d807", "/calculate-d807", "/calculate/d8.07" })
	public String calculateD807() {
		logger.debug("-------calculateD807 requested");
		JSONObject result = kpiD807CalculationService.calculateAndSaveD807(null);
		onKpiSyncCompleted("D8.07");
		return result.toString();
	}

	/**
	 * POST / GET /kpi/calculate/d804 - Manually trigger calculation for KPI D8.04
	 */
	@RequestMapping(value = { "/calculate/d804", "/calculate-d804", "/calculate/d8.04" })
	public String calculateD804() {
		logger.debug("-------calculateD804 requested");
		JSONObject result = kpiD804CalculationService.calculateAndSaveD804(null);
		onKpiSyncCompleted("D8.04");
		return result.toString();
	}

	/**
	 * Generic trigger by KPI code (e.g. /kpi/sync/K6.05 or /kpi/sync/k605)
	 */
	@RequestMapping(value = { "/sync/{code}" })
	public String syncKpiByCode(@PathVariable("code") String code) {
		if (code == null)
			return "{\"status\":\"ERROR\",\"message\":\"Missing code\"}";
		String c = code.trim().toUpperCase().replace(".", "");
		switch (c) {
			case "K605":
				return calculateK605();
			case "D807":
				return calculateD807();
			case "D804":
				return calculateD804();
			case "G201":
				return calculateG201();
			case "G205":
				return calculateG205();
			case "N303":
				return calculateN303();
			case "N306":
				return calculateN306();
			case "N308":
				return calculateN308();
			default:
				JSONObject err = new JSONObject();
				err.put("status", "ERROR");
				err.put("message", "Chưa hỗ trợ đồng bộ tự động cho mã KPI: " + code);
				return err.toString();
		}
	}

	@PostMapping("/approve")
	public String approveKpiData(@RequestBody String sReq) {
		logger.debug("-------approveKpiData:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String sessionId = jin.optString("session_id", "");
			int kpiId = jin.getInt("kpi_id");
			String deptId = jin.has("department_id") && !jin.isNull("department_id")
					? jin.get("department_id").toString()
					: null;

			struct_session sst = sessionService.getSessionInfo(sessionId);
			String userId = sst != null ? String.valueOf(sst.UserID) : "system";

			JSONObject result = kpiExtend.approveKpiData(kpiId, deptId, userId);
			jout.put("code", result.getInt("code"));
			jout.put("description", result.getString("description"));
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi phê duyệt: " + e.getMessage());
		}
		return jout.toString();
	}

	@PostMapping("/unapprove")
	public String unapproveKpiData(@RequestBody String sReq) {
		logger.debug("-------unapproveKpiData:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String sessionId = jin.optString("session_id", "");
			int kpiId = jin.getInt("kpi_id");
			String deptId = jin.has("department_id") && !jin.isNull("department_id")
					? jin.get("department_id").toString()
					: null;

			struct_session sst = sessionService.getSessionInfo(sessionId);
			String userId = sst != null ? String.valueOf(sst.UserID) : "system";

			JSONObject result = kpiExtend.unapproveKpiData(kpiId, deptId, userId);
			jout.put("code", result.getInt("code"));
			jout.put("description", result.getString("description"));
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi hủy phê duyệt: " + e.getMessage());
		}
		return jout.toString();
	}

	/**
	 * POST /kpi/employee-assignments/assign or POST /kpi/employee-assignments
	 * Save/update employee KPI assignment(s)
	 */
	@PostMapping(value = { "/employee-assignments/assign", "/employee-assignments" })
	public String assignEmployeeKpi(@RequestBody String sReq) {
		logger.debug("-------assignEmployeeKpi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);

			if (jin.has("data") && jin.get("data") instanceof JSONArray) {
				JSONArray jsAssignments = jin.getJSONArray("data");
				int count = 0;
				JSONArray results = new JSONArray();
				for (int i = 0; i < jsAssignments.length(); i++) {
					JSONObject item = jsAssignments.getJSONObject(i);
					Integer assignmentId = item.has("assignment_id") ? item.getInt("assignment_id") : null;
					Integer employeeId = item.has("employee_id") ? item.getInt("employee_id")
							: (item.has("assigned_to") ? item.getInt("assigned_to") : null);
					String assignedBy = item.optString("assigned_by", "system");
					Boolean allowManualOverride = item.has("allow_manual_override")
							? item.getBoolean("allow_manual_override")
							: null;
					Boolean isOverridden = item.has("is_overridden") ? item.getBoolean("is_overridden") : null;

					JSONObject res = kpiExtend.saveEmployeeAssignment(assignmentId, employeeId, assignedBy,
							allowManualOverride, isOverridden);
					results.put(res);
					if (res.optInt("code") == 200)
						count++;
				}
				jout.put("code", 200);
				jout.put("description", "Thành công");
				jout.put("processed_count", count);
				jout.put("details", results);
				return jout.toString();
			}

			Integer assignmentId = jin.has("assignment_id") ? jin.getInt("assignment_id") : null;
			Integer employeeId = jin.has("employee_id") ? jin.getInt("employee_id")
					: (jin.has("assigned_to") ? jin.getInt("assigned_to") : null);
			String assignedBy = jin.optString("assigned_by", "system");
			Boolean allowManualOverride = jin.has("allow_manual_override") ? jin.getBoolean("allow_manual_override")
					: null;
			Boolean isOverridden = jin.has("is_overridden") ? jin.getBoolean("is_overridden") : null;

			JSONObject res = kpiExtend.saveEmployeeAssignment(assignmentId, employeeId, assignedBy, allowManualOverride,
					isOverridden);
			return res.toString();
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi phân công cá nhân: " + e.getMessage());
			return jout.toString();
		}
	}

	/**
	 * POST /kpi/employee-assignments/batch - Batch assign employees to KPI
	 * assignments
	 */
	@PostMapping("/employee-assignments/batch")
	public String batchAssignEmployeeKpi(@RequestBody String sReq) {
		return assignEmployeeKpi(sReq);
	}

	/**
	 * GET /kpi/employee-assignments/by-department/{departmentId} - Get all employee
	 * assignments for a department
	 */
	@GetMapping("/employee-assignments/by-department/{departmentId}")
	public String getEmployeeAssignmentsByDepartment(@PathVariable Object departmentId) {
		logger.debug("-------getEmployeeAssignmentsByDepartment:" + departmentId);
		JSONObject jout = new JSONObject();
		try {
			JSONArray assignments = kpiExtend.getEmployeeAssignmentsByDepartment(departmentId);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("department_id", departmentId);
			jout.put("assignments", assignments);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi lấy danh sách phân công cá nhân theo đơn vị: " + e.getMessage());
		}
		return jout.toString();
	}

	/**
	 * GET /kpi/employee-assignments/by-employee/{employeeId} - Get all KPI
	 * assignments for a specific employee
	 */
	@GetMapping("/employee-assignments/by-employee/{employeeId}")
	public String getEmployeeAssignmentsByEmployee(@PathVariable Integer employeeId) {
		logger.debug("-------getEmployeeAssignmentsByEmployee:" + employeeId);
		JSONObject jout = new JSONObject();
		try {
			JSONArray assignments = kpiExtend.getEmployeeAssignmentsByEmployee(employeeId);
			jout.put("code", 200);
			jout.put("description", "Thành công");
			jout.put("employee_id", employeeId);
			jout.put("assignments", assignments);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi lấy danh sách KPI phân công cho cá nhân: " + e.getMessage());
		}
		return jout.toString();
	}

	/**
	 * GET /kpi/employee-assignments/{employeeAssignmentId} - Get single employee
	 * assignment
	 */
	@GetMapping("/employee-assignments/{employeeAssignmentId}")
	public String getEmployeeAssignmentById(@PathVariable Integer employeeAssignmentId) {
		logger.debug("-------getEmployeeAssignmentById:" + employeeAssignmentId);
		JSONObject jout = new JSONObject();
		try {
			JSONObject assignment = kpiExtend.getEmployeeAssignmentById(employeeAssignmentId);
			if (assignment.length() == 0) {
				jout.put("code", 404);
				jout.put("description", "Không tìm thấy phân công cá nhân");
			} else {
				jout.put("code", 200);
				jout.put("description", "Thành công");
				jout.put("assignment", assignment);
			}
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi lấy thông tin phân công cá nhân: " + e.getMessage());
		}
		return jout.toString();
	}

	/**
	 * PUT /kpi/employee-assignments/{employeeAssignmentId} - Update employee
	 * assignment status / override flags
	 */
	@PutMapping("/employee-assignments/{employeeAssignmentId}")
	public String updateEmployeeAssignment(@PathVariable Integer employeeAssignmentId, @RequestBody String sReq) {
		logger.debug("-------updateEmployeeAssignment:" + employeeAssignmentId + " -> " + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			Boolean allowManualOverride = jin.has("allow_manual_override") ? jin.getBoolean("allow_manual_override")
					: null;
			Boolean isOverridden = jin.has("is_overridden") ? jin.getBoolean("is_overridden") : null;

			JSONObject result = kpiExtend.updateEmployeeAssignmentFlags(employeeAssignmentId, allowManualOverride,
					isOverridden);
			return result.toString();
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi cập nhật phân công cá nhân: " + e.getMessage());
			return jout.toString();
		}
	}

	/**
	 * DELETE /kpi/employee-assignments/{employeeAssignmentId} - Delete employee
	 * assignment
	 */
	@DeleteMapping("/employee-assignments/{employeeAssignmentId}")
	public String deleteEmployeeAssignment(@PathVariable Integer employeeAssignmentId) {
		logger.debug("-------deleteEmployeeAssignment:" + employeeAssignmentId);
		JSONObject jout = new JSONObject();
		try {
			JSONObject result = kpiExtend.deleteEmployeeAssignment(employeeAssignmentId);
			return result.toString();
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi xóa phân công cá nhân: " + e.getMessage());
			return jout.toString();
		}
	}

	/**
	 * DELETE /kpi/employee-assignments/by-assignment/{assignmentId} - Delete
	 * employee assignment by department assignment_id
	 */
	@DeleteMapping("/employee-assignments/by-assignment/{assignmentId}")
	public String deleteEmployeeAssignmentByAssignmentId(@PathVariable Integer assignmentId) {
		logger.debug("-------deleteEmployeeAssignmentByAssignmentId:" + assignmentId);
		JSONObject jout = new JSONObject();
		try {
			JSONObject result = kpiExtend.deleteEmployeeAssignmentByAssignmentId(assignmentId);
			return result.toString();
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi xóa phân công cá nhân theo assignment_id: " + e.getMessage());
			return jout.toString();
		}
	}

	/**
	 * POST /kpi/recalculate-vertices - Recalculate and update all vertex targets,
	 * actuals, and scores
	 */
	@RequestMapping(value = "/recalculate-vertices", method = { RequestMethod.GET,
			RequestMethod.POST }, produces = "application/json;charset=UTF-8")
	public String recalculateVertices() {
		logger.debug("-------recalculateVertices");
		JSONObject jout = new JSONObject();
		try {
			JSONObject res = kpiExtend.recalculateAllVertexValues();
			jout.put("code", 200);
			jout.put("status", "SUCCESS");
			jout.put("description", "Tính toán lại và cập nhật giá trị các đỉnh chiều (Vertices) thành công!");
			jout.put("data", res);
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("status", "ERROR");
			jout.put("description", "Lỗi tính toán lại đỉnh chiều: " + e.getMessage());
		}
		return jout.toString();
	}

	/**
	 * POST /kpi/unlockAutoSync - Unlock a specific period from manual override lock
	 * so automated updates can resume
	 */
	@PostMapping(value = "/unlockAutoSync", produces = "application/json;charset=UTF-8")
	public String unlockAutoSync(@RequestBody String sReq) {
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String sessionId = jin.optString("session_id", "");
			struct_session sst = sessionService.getSessionInfo(sessionId);
			if (sst == null) {
				jout.put("code", 401);
				jout.put("description", "Phiên đăng nhập hết hạn hoặc không hợp lệ.");
				return jout.toString();
			}

			int kpiId = jin.getInt("kpi_id");
			int periodId = jin.getInt("period_id");
			String deptId = jin.has("department_id") && !jin.isNull("department_id")
					? jin.get("department_id").toString()
					: null;

			JSONObject res = kpiExtend.unlockPeriodAutoSync(kpiId, periodId, deptId, String.valueOf(sst.UserID));
			return res.toString();
		} catch (Exception e) {
			logger.error("Unexpected error", e);
			jout.put("code", 500);
			jout.put("description", "Lỗi khi mở khóa tự động cập nhật: " + e.getMessage());
			return jout.toString();
		}
	}
}
