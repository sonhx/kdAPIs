package com.kd;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.session.SessionService;
import com.session.struct_session;

@RestController
@RequestMapping("/kd")
public class KdService {

	private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(KdService.class);

	@Autowired
	private KdExtend kdExtend;

	@Autowired
	private SessionService sessionService;

	@Autowired
	private StandardFrameTemplateService standardFrameTemplateService;

	@PostMapping("/list")
	public String listKdApi(@RequestBody String sReq) {
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int loai_hinh = jin.has("loai_hinh") ? jin.getInt("loai_hinh") : -1;
			int ct_id = jin.has("ct_id") ? jin.getInt("ct_id") : -1;

			JSONArray jsaKds = kdExtend.listKdbyCT(loai_hinh, ct_id);
			jout.put("list_kd", jsaKds);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		return jout.toString();
	}

	@PostMapping("/list_cycle_ed")
	public String listCycleApi_ed(@RequestBody String sReq) {
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			int loai_hinh = jin.has("loai_hinh") ? jin.getInt("loai_hinh") : -1;
			int ct_id = jin.has("ct_id") ? jin.getInt("ct_id") : -1;

			JSONArray jsaCycles = kdExtend.listKdbyCT(loai_hinh, ct_id);
			jout.put("list_cycle", jsaCycles);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		return jout.toString();
	}

	@PostMapping("/list_nganh_dt")
	public String listNganhDTApi(@RequestBody String sReq) {
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			int kd_id = jin.has("kd_id") ? jin.getInt("kd_id") : -1;

			JSONArray jsaCTKds = kdExtend.listNganhDT(kd_id);
			jout.put("list_ct", jsaCTKds);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		return jout.toString();
	}

	@PostMapping("/edit")
	public String editKdApi(@RequestBody String sReq) {
		logger.debug("-------editKdApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int id = jin.getInt("id");
			int loai_hinh_id = jin.getInt("loai_hinh_id");
			int FromYear = jin.getInt("_from");
			int ToYear = jin.getInt("_to");
			int cycle = jin.getInt("cycle");
			int standard_id = jin.getInt("standard_id");
			int status = jin.getInt("status");

			kdExtend.updateKd(id, loai_hinh_id, FromYear, ToYear, cycle, standard_id, status, sst.UserID);
			jout.put("description", "Thành công");
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(editKdApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/delete")
	public String deleteKdApi(@RequestBody String sReq) {
		logger.debug("-------deleteKdApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int id = jin.getInt("id");
			kdExtend.deleteKd(id);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(deleteKdApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/is_deletable")
	public String isKDDeletableApi(@RequestBody String sReq) {
		logger.debug("-------isKDDeletableApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int id = jin.getInt("id");
			if (kdExtend.isDeletable(id)) {
				jout.put("is_deletable", true);
			} else {
				jout.put("is_deletable", false);
			}
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(isKDDeletableApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/setcurrent")
	public String setCurrent(@RequestBody String sReq) {
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session = jin.getString("session_id");
			int id = jin.getInt("id");

			struct_session sst = sessionService.getSessionInfo(session);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			kdExtend.setCurrentKd(id, sst.UserID);
			jout.put("code", 200);
			jout.put("description", "Thành công");
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON parse error:" + e + "\"}";
		}
		return jout.toString();
	}

	@PostMapping("/add")
	public String addKdApi(@RequestBody String sReq) {
		logger.debug("-------addKdApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			String ten = jin.has("ten") ? jin.getString("ten") : "";
			String ghi_chu = jin.has("ghi_chu") ? jin.getString("ghi_chu") : "";
			int loai_hinh_id = jin.getInt("loai_hinh_id");
			int FromYear = jin.getInt("_from");
			int ToYear = jin.getInt("_to");
			int ct_id = jin.getInt("ct_id");
			int standard_id = jin.getInt("standard_id");

			boolean initFrame = !jin.has("init_frame") || jin.optBoolean("init_frame", true);
			Integer templateId = (jin.has("template_id") && !jin.isNull("template_id") && !jin.optString("template_id", "").isBlank())
				? jin.getInt("template_id") : null;

			int newKdId = kdExtend.addKd(ten, loai_hinh_id, FromYear, ToYear, ct_id, standard_id, ghi_chu, sst.UserID);
			String doituongKd = kdExtend.getProgramAbbrById(ct_id);
			int createdFrameNodes = 0;
			if (initFrame && newKdId > 0) {
				createdFrameNodes = standardFrameTemplateService.instantiateFrameForKd(newKdId, doituongKd, templateId, standard_id, sst.UserID);
			}

			jout.put("code", 200);
			jout.put("kd_id", newKdId);
			jout.put("doituong_kd", doituongKd);
			jout.put("created_frame_nodes", createdFrameNodes);
			jout.put("description", createdFrameNodes > 0
				? "Tạo đợt kiểm định thành công và đã khởi tạo " + createdFrameNodes + " nhánh khung minh chứng!"
				: "Thành công");
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(addKdApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/create_standard")
	public String createStandardApi(@RequestBody String sReq) {
		logger.debug("-------createStandardApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			String ten = jin.getString("ten");
			String abbr = jin.has("abbr") ? jin.getString("abbr") : "";
			int loaihinh_id = jin.getInt("loaihinh_id");

			kdExtend.createStandard(ten, abbr, loaihinh_id, sst.UserID);
			jout.put("code", 200);
			jout.put("description", "Thành công");
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(createStandardApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/list_standard")
	public String listStandardApi(@RequestBody String sReq) {
		logger.debug("-------listStandardApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			int loaihinh_id = jin.has("loaihinh_id") ? jin.getInt("loaihinh_id") : -1;

			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			JSONArray jsaStandards = kdExtend.listStandard(loaihinh_id);
			jout.put("list_standard", jsaStandards);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(listStandardApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/list_loaihinh")
	public String listLoaihinhApi(@RequestBody String sReq) {
		logger.debug("-------listLoaihinhApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");

			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			JSONArray jsaLoaihinh = kdExtend.listLoaihinh();
			jout.put("list", jsaLoaihinh);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(listLoaihinhApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/edit_standard")
	public String editStandardApi(@RequestBody String sReq) {
		logger.debug("-------editStandardApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			String ten = jin.getString("ten");
			String abbr = jin.getString("abbr");
			int id = jin.getInt("id");

			kdExtend.updateStandard(id, ten, abbr, sst.UserID);
			jout.put("description", "Thành công");
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(editStandardApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/delete_standard")
	public String deleteStandardApi(@RequestBody String sReq) {
		logger.debug("-------deleteStandardApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int id = jin.getInt("id");
			kdExtend.deleteStandard(id);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(deleteStandardApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/create_cycle")
	public String createCycleApi(@RequestBody String sReq) {
		logger.debug("-------createCycleApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			String ten = jin.getString("ten");
			int standard_id = jin.getInt("standard_id");
			int _from = jin.getInt("from");
			int _to = jin.getInt("to");

			kdExtend.createCycle(ten, standard_id, _from, _to, sst.UserID);
			jout.put("code", 200);
			jout.put("description", "Thành công");
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(createCycleApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/list_cycle_by_standard")
	public String listCycleByStandardApi(@RequestBody String sReq) {
		logger.debug("-------listCycleByStandardApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");

			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int standard_id = jin.has("standard_id") ? jin.getInt("standard_id") : -1;
			JSONArray jsaCycles = kdExtend.listCycleByStandard(standard_id);

			jout.put("list_cycle", jsaCycles);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(listCycleByStandardApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/list_cycle_by_loaihinh")
	public String listCycleByLoaihinhApi(@RequestBody String sReq) {
		logger.debug("-------listCycleByLoaihinhApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");

			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int loaihinh_id = jin.has("loaihinh_id") ? jin.getInt("loaihinh_id") : -1;
			JSONArray jsaCycles = kdExtend.listCycleByLoaihinh(loaihinh_id);

			jout.put("list_cycle", jsaCycles);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(listCycleByLoaihinhApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/edit_cycle")
	public String editCycleApi(@RequestBody String sReq) {
		logger.debug("-------editCycleApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			String ten = jin.getString("ten");
			int id = jin.getInt("id");
			int _from = jin.getInt("from");
			int _to = jin.getInt("to");

			kdExtend.updateCycle(id, ten, _from, _to, sst.UserID);
			jout.put("description", "Thành công");
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(editCycleApi):" + jout.toString());
		return jout.toString();
	}

	@PostMapping("/delete_cycle")
	public String deleteCycleApi(@RequestBody String sReq) {
		logger.debug("-------deleteCycleApi:" + sReq);
		JSONObject jout = new JSONObject();
		try {
			JSONObject jin = new JSONObject(sReq);
			String session_id = jin.getString("session_id");
			struct_session sst = sessionService.getSessionInfo(session_id);
			if (sst == null)
				return "{\"code\":" + 700 + ", \"description\":\"" + "Chưa đăng nhập" + "\"}";

			int id = jin.getInt("id");
			kdExtend.deleteCycle(id);
			jout.put("code", 200);
		} catch (JSONException e) {
			logger.error("Unexpected error", e);
			return "{\"code\":" + 800 + ", \"description\":\"" + "JSON error: Thiếu tham số? " + e.getMessage() + "\"}";
		}
		logger.debug("RES(deleteCycleApi):" + jout.toString());
		return jout.toString();
	}
}
