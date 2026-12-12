package dev.blindtalk;

import java.util.*;

/**
 * 将训练作业转换为页面可用的状态摘要，供会话查询与作业接口共用。
 * 隐藏内部执行字段，补充等待、重试、配置修复或重新开始等恢复动作。
 */
final class JobView {
  static Map<String,Object> of(Map<String,Object> source) {
    var row=new LinkedHashMap<>(source);
    for(String key:List.of("lease_token","request_hash","request_id","lease_until"))row.remove(key);
    refreshRecovery(row);
    return row;
  }

  static void refreshRecovery(Map<String,Object> row) {
    String state=(String)row.get("state"),code=(String)row.get("error_code");
    String action="NONE";
    if("QUEUED".equals(state)||"RUNNING".equals(state))action="WAIT";
    if("FAILED".equals(state))action="AUDIO_INVALID".equals(code)||"INPUT_INVALID".equals(code)?"RESTART":
        "PROVIDER_CONFIG".equals(code)||"INVALID_DIAGNOSIS".equals(code)||"ASR_INVALID".equals(code)?"CONFIGURE_RETRY":"RETRY";
    if("BUDGET_EXHAUSTED".equals(code))action=row.get("next_run") instanceof Number n&&n.longValue()>System.currentTimeMillis()?"WAIT_BUDGET":"RETRY";
    if ("QUEUED".equals(state) && "CIRCUIT_OPEN".equals(row.get("wait_reason"))) {
      action = "WAIT";
      row.put("last_error", "上游服务暂不可用，系统将在冷却后自动继续处理");
    }
    row.put("recovery_action",action);
    row.put("can_retry",List.of("RETRY","CONFIGURE_RETRY").contains(action));
  }
}
