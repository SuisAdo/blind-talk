package dev.blindtalk;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 评测调用的追加式传输观察，记录成功、失败、未知以及迟到或矛盾事实。
 * 由 CallControl 写入、EvaluationReports 读取；不接受业务结果、不重新占预算，迟到事实不覆盖当前结果。
 */
public final class CallObservations {
  static void record(JdbcTemplate db,TransactionTemplate tx,CallControl.Evaluation context,String call,
      String outcome,Integer status,String responseHash,long elapsed) {
    if(!Set.of("SUCCESS","FAILED","UNKNOWN").contains(outcome))throw new IllegalArgumentException("observation");
    String hash=Support.hash(Feedback.canonical(Arrays.asList(outcome,status,responseHash)));
    tx.executeWithoutResult(transaction->{
      var run=db.queryForMap("SELECT * FROM eval_run WHERE id=? AND owner_user_id=? FOR UPDATE",context.run(),context.owner());
      var saved=db.queryForMap("SELECT * FROM provider_call WHERE id=? AND scope='EVALUATION' FOR UPDATE",call);
      if(!context.run().equals(saved.get("eval_run_id"))||!context.unit().equals(saved.get("eval_unit_id"))
          ||!context.attempt().equals(saved.get("eval_attempt_id"))||!context.owner().equals(saved.get("budget_user_id"))
          ||!context.token().equals(saved.get("lease_token")))throw Support.conflict("调用观察与原授权不匹配");
      if(db.queryForObject("SELECT COUNT(*) FROM call_observation WHERE call_id=? AND observation_hash=?",Integer.class,call,hash)>0)return;
      var prior=db.queryForList("SELECT result,http_status,response_hash FROM call_observation WHERE call_id=?",call);
      boolean conflicting=prior.stream().anyMatch(p->!"UNKNOWN".equals(p.get("result"))&&!"UNKNOWN".equals(outcome)
          &&(!outcome.equals(p.get("result"))||!Objects.equals(status,p.get("http_status"))||!Objects.equals(responseHash,p.get("response_hash"))));
      var unit=db.queryForMap("SELECT state,current_attempt_id FROM eval_unit WHERE id=? AND run_id=?",context.unit(),context.run());
      long now=CallControl.databaseTime(db);
      boolean late=!"RUNNING".equals(run.get("state"))||!context.token().equals(run.get("execution_token"))
          ||((Number)run.get("lease_until")).longValue()<=now||!"RUNNING".equals(unit.get("state"))||!context.attempt().equals(unit.get("current_attempt_id"));
      db.update("INSERT INTO call_observation(id,call_id,observation_hash,result,http_status,response_hash,elapsed_ms,late,conflicting,observed_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
          Support.id(),call,hash,outcome,status,responseHash,Math.max(0,elapsed),late,conflicting,now);
      // Only the first current observation updates the convenient summary. History is never overwritten.
      if(!late&&prior.isEmpty())db.update("UPDATE provider_call SET result=?,http_status=?,elapsed_ms=? WHERE id=?",outcome,status,Math.max(0,elapsed),call);
      db.update("UPDATE eval_run SET revision=revision+1 WHERE id=?",context.run());
      if(conflicting)org.slf4j.LoggerFactory.getLogger(CallObservations.class).warn("call_observation_conflict runId={} callId={}",context.run(),call);
    });
  }
  private CallObservations() {}
}
