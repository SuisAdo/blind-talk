package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 用户对转写、诊断或重复追问的反馈及证据快照服务。
 * 从训练现场固定目标与许可版本，供页面回看和 QualityReview 复核；反馈不改原回答，也不重新调用模型。
 */
@Service
public class Feedback {
  public static final String SCHEMA = "feedback-evidence-v1";
  private static final Set<String> TYPES = Set.of("TRANSCRIPT_ERROR", "DIAGNOSIS_DISPUTE", "REPEATED_FOLLOWUP");
  public record Span(@NotNull Integer start, @NotNull Integer end, @NotBlank String quote) {}
  public record Input(@NotBlank String requestId, @NotBlank String type, @NotBlank String targetHash,
                      @Valid Span span, @Size(max=200) String checkpoint,
                      @Size(max=1000) String suggestion, @Size(max=1000) String comment,
                      Boolean allowEvaluation) {}
  public record Permission(@Min(0) long version, @NotNull Boolean allowEvaluation) {}
  public record Submission(boolean created, Map<String,Object> feedback) {}
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final Catalog catalog;
  private final ReadCache readCache;

  public Feedback(JdbcTemplate db, TransactionTemplate tx, Catalog catalog, ReadCache readCache) {
    this.db=db; this.tx=tx; this.catalog=catalog; this.readCache=readCache;
  }

  /** Object keys are ordered, array order and every original string are preserved. */
  private static Object ordered(JsonNode node) {
    if(node.isObject()) {
      var result=new TreeMap<String,Object>();
      node.fields().forEachRemaining(e->result.put(e.getKey(),ordered(e.getValue())));
      return result;
    }
    if(node.isArray()) {
      var result=new ArrayList<Object>(); node.forEach(n->result.add(ordered(n))); return result;
    }
    return node;
  }
  static String canonical(Object value) { return Support.json(ordered(Support.JSON.valueToTree(value))); }
  private static Object json(Object value) { return value==null?null:Support.read(value.toString(),JsonNode.class); }
  private static Map<String,Object> fields(Map<String,Object> row, String... keys) {
    var result=new LinkedHashMap<String,Object>();
    for(String key:keys)result.put(key,row.get(key)); return result;
  }
  private static String hash(String type, Object value) {
    return Support.hash(canonical(Map.of("schema",SCHEMA,"type",type,"value",value)));
  }

  public static Map<String,String> targets(Map<String,Object> turn, Map<String,Object> next) {
    var result=new LinkedHashMap<String,String>();
    Object transcript=turn.get("transcript");
    if(turn.get("audio_id")!=null && transcript instanceof String s && !s.isBlank())
      result.put("TRANSCRIPT_ERROR",hash("TRANSCRIPT_ERROR",s));
    if(turn.get("diagnosis")!=null) {
      result.put("DIAGNOSIS_DISPUTE",hash("DIAGNOSIS_DISPUTE",json(turn.get("diagnosis"))));
      if(next!=null) {
        var target=new LinkedHashMap<String,Object>();
        target.put("diagnosis",json(turn.get("diagnosis")));
        target.put("routing",json(turn.get("routing_decision")));
        target.put("next",fields(next,"id","kind","prompt_id","prompt_text","reference_text"));
        result.put("REPEATED_FOLLOWUP",hash("REPEATED_FOLLOWUP",target));
      }
    }
    return result;
  }

  public void enrich(String user, String session, List<Map<String,Object>> turns) {
    var summaries=db.queryForList("SELECT * FROM training_feedback WHERE user_id=? AND session_id=? ORDER BY created_at DESC,id DESC LIMIT 100",user,session);
    for(int i=0;i<turns.size();i++) {
      var turn=turns.get(i);
      var next=i+1<turns.size()?turns.get(i+1):null;
      if(next!=null && ((Number)next.get("turn_number")).intValue()!=((Number)turn.get("turn_number")).intValue()+1)
        next=null;
      turn.put("feedbackTargets",targets(turn,next));
      turn.put("feedbacks",summaries.stream().filter(f->f.get("turn_id").equals(turn.get("id"))).map(this::summary).toList());
    }
  }

  private Map<String,Object> session(String user,String id) {
    var rows=db.queryForList("SELECT * FROM training_session WHERE id=? AND user_id=? FOR UPDATE",id,user);
    if(rows.isEmpty())throw missing(); return rows.getFirst();
  }
  private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND,"资源不存在"); }
  private static void validate(Input in) {
    if(in==null || in.requestId()==null || !in.requestId().matches("[A-Za-z0-9_-]{8,80}")
        || in.type()==null || !TYPES.contains(in.type()) || in.targetHash()==null || !in.targetHash().matches("[a-f0-9]{64}"))
      throw Support.bad("反馈请求、类型或内容版本无效");
    if(in.suggestion()!=null && in.suggestion().length()>1000 || in.comment()!=null && in.comment().length()>1000
        || in.checkpoint()!=null && in.checkpoint().length()>200)throw Support.bad("反馈内容过长");
    if(in.span()==null && (in.comment()==null||in.comment().isBlank()) && (in.suggestion()==null||in.suggestion().isBlank()))
      throw Support.bad("请选择原文片段或填写说明、建议");
  }
  private static boolean boundary(String text,int index) {
    return index==0 || index==text.length() || !(Character.isHighSurrogate(text.charAt(index-1)) && Character.isLowSurrogate(text.charAt(index)));
  }
  private static void validateSpan(Span span,String text) {
    if(span==null)return;
    if(text==null || span.start()==null || span.end()==null || span.start()<0 || span.end()<=span.start() || span.end()>text.length()
        || !boundary(text,span.start()) || !boundary(text,span.end()) || !text.substring(span.start(),span.end()).equals(span.quote()))
      throw Support.bad("原文片段与位置不一致，请重新选择");
  }

  public Submission submit(String user,String sessionId,String turnId,Input in) {
    validate(in);
    var request=new LinkedHashMap<String,Object>();
    request.put("session",sessionId); request.put("turn",turnId); request.put("input",in);
    // Absent permission means false, including for idempotency fingerprints.
    var normalized=Support.JSON.valueToTree(in).deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode)normalized).put("allowEvaluation",Boolean.TRUE.equals(in.allowEvaluation()));
    request.put("input",normalized);
    String fingerprint=Support.hash(canonical(request));
    try {
      return tx.execute(status->{
        var current=session(user,sessionId);
        var turns=db.queryForList("SELECT * FROM training_turn WHERE session_id=? ORDER BY turn_number FOR UPDATE",sessionId);
        var turn=turns.stream().filter(t->turnId.equals(t.get("id"))).findFirst().orElseThrow(Feedback::missing);
        var previous=db.queryForList("SELECT * FROM training_feedback WHERE user_id=? AND request_id=?",user,in.requestId());
        if(!previous.isEmpty()) {
          var old=previous.getFirst();
          if(!fingerprint.equals(old.get("request_hash")))throw Support.conflict("请求 ID 已用于不同反馈");
          return new Submission(false,detail(user,(String)old.get("id")));
        }
        int number=((Number)turn.get("turn_number")).intValue();
        var next=turns.stream().filter(t->((Number)t.get("turn_number")).intValue()==number+1).findFirst().orElse(null);
        String target=targets(turn,next).get(in.type());
        if(target==null)throw Support.bad("本轮暂不支持此类反馈");
        if(!target.equals(in.targetHash()))throw Support.conflict("反馈对象已变化，草稿已保留，请核对最新内容");
        validateSpan(in.span(),(String)turn.get("transcript"));
        var question=catalog.get((String)current.get("question_id"));
        if(in.checkpoint()!=null && !in.checkpoint().isBlank() && !question.checkpoints().contains(in.checkpoint()))throw Support.bad("考查点不属于本题");
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("schemaVersion",SCHEMA); evidence.put("questionVersion",current.get("question_id"));
        evidence.put("sessionId",sessionId); evidence.put("turnId",turnId); evidence.put("question",question);
        evidence.put("turn",evidenceTurn(turn));
        evidence.put("history",turns.stream().filter(t->((Number)t.get("turn_number")).intValue()<number).map(Feedback::evidenceTurn).toList());
        evidence.put("actualNext",next==null?null:fields(next,"id","kind","prompt_id","prompt_text","reference_text"));
        Object audio=null;
        if(turn.get("audio_id")!=null) {
          var files=db.queryForList("SELECT id,content_type,size_bytes,content_hash FROM audio_file WHERE id=? AND user_id=?",turn.get("audio_id"),user);
          if(!files.isEmpty())audio=files.getFirst();
        }
        evidence.put("audio",audio);
        String payload=canonical(evidence),id=Support.id(); long now=System.currentTimeMillis();
        db.update("INSERT INTO training_feedback(id,user_id,session_id,turn_id,request_id,request_hash,type,target_hash,span_start,span_end,quote_text,checkpoint,suggestion,comment_text,evaluation_permission,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            id,user,sessionId,turnId,in.requestId(),fingerprint,in.type(),target,in.span()==null?null:in.span().start(),in.span()==null?null:in.span().end(),in.span()==null?null:in.span().quote(),in.checkpoint(),in.suggestion(),in.comment(),Boolean.TRUE.equals(in.allowEvaluation()),now);
        db.update("INSERT INTO feedback_snapshot(feedback_id,schema_version,source_hash,payload) VALUES(?,?,?,?)",id,SCHEMA,Support.hash(payload),payload);
        event(id,user,"CREATED",null,0,Map.of("allowEvaluation",Boolean.TRUE.equals(in.allowEvaluation())),now);
        db.update("UPDATE training_session SET version=version+1 WHERE id=?",sessionId);
        readCache.invalidateSessionAfterCommit(sessionId,((Number)current.get("version")).longValue()+1);
        return new Submission(true,detail(user,id));
      });
    } catch(DuplicateKeyException e) {
      // Same request ID can race across two different session locks.
      var old=db.queryForList("SELECT id,request_hash FROM training_feedback WHERE user_id=? AND request_id=?",user,in.requestId());
      if(old.isEmpty() || !fingerprint.equals(old.getFirst().get("request_hash")))throw Support.conflict("请求 ID 已用于不同反馈");
      return new Submission(false,detail(user,(String)old.getFirst().get("id")));
    }
  }

  private static Map<String,Object> evidenceTurn(Map<String,Object> row) {
    var result=fields(row,"id","turn_number","kind","prompt_id","prompt_text","reference_text","answer_text","audio_id","transcript");
    for(String field:List.of("diagnosis","routing_decision","transcript_hints"))result.put(field,json(row.get(field)));
    return result;
  }
  private Map<String,Object> owned(String user,String id) {
    var rows=db.queryForList("SELECT * FROM training_feedback WHERE id=? AND user_id=?",id,user);
    if(rows.isEmpty())throw missing();return rows.getFirst();
  }
  private Map<String,Object> summary(Map<String,Object> row) {
    var result=new LinkedHashMap<String,Object>();
    result.put("id",row.get("id")); result.put("sessionId",row.get("session_id"));result.put("turnId",row.get("turn_id"));
    result.put("type",row.get("type"));result.put("status",row.get("review_state"));result.put("version",row.get("version"));
    result.put("allowEvaluation",row.get("evaluation_permission"));result.put("createdAt",row.get("created_at"));return result;
  }
  public Map<String,Object> detail(String user,String id) {
    return tx.execute(status->{
      var row=owned(user,id);var result=summary(row);
      result.put("targetHash",row.get("target_hash"));result.put("comment",row.get("comment_text"));result.put("suggestion",row.get("suggestion"));result.put("checkpoint",row.get("checkpoint"));
      result.put("span",row.get("span_start")==null?null:Map.of("start",row.get("span_start"),"end",row.get("span_end"),"quote",row.get("quote_text")));
      var snapshot=db.queryForMap("SELECT * FROM feedback_snapshot WHERE feedback_id=?",id);
      result.put("sourceHash",snapshot.get("source_hash"));result.put("snapshot",json(snapshot.get("payload")));
      // Reviewer identities and internal execution metadata are never part of this API.
      var reviews=db.queryForList("SELECT conclusion,payload FROM feedback_review WHERE feedback_id=? ORDER BY revision DESC LIMIT 1",id);
      result.put("conclusion",reviews.isEmpty()?null:Map.of("result",reviews.getFirst().get("conclusion"),"message",Support.read((String)reviews.getFirst().get("payload"),JsonNode.class).path("reason").asText()));
      return result;
    });
  }
  public Map<String,Object> permission(String user,String id,Permission in) {
    if(in==null || in.version()<0 || in.allowEvaluation()==null)throw Support.bad("许可版本无效");
    var initial=owned(user,id);
    return tx.execute(status->{
      String sessionId=(String)initial.get("session_id");
      var current=session(user,sessionId);
      var row=db.queryForMap("SELECT * FROM training_feedback WHERE id=? AND user_id=? FOR UPDATE",id,user);
      long version=((Number)row.get("version")).longValue();
      if(version!=in.version())throw Support.conflict("反馈状态已变化，请刷新后再操作");
      if(!Objects.equals(row.get("evaluation_permission"),in.allowEvaluation())) {
        if(db.update("UPDATE training_feedback SET evaluation_permission=?,version=version+1,permission_revision=permission_revision+1 WHERE id=? AND version=?",in.allowEvaluation(),id,version)!=1)throw Support.conflict("反馈状态已变化");
        event(id,user,"EVALUATION_PERMISSION",version,version+1,Map.of("allowEvaluation",in.allowEvaluation()),System.currentTimeMillis());
        if(!in.allowEvaluation()) {
          long permission=((Number)row.get("permission_revision")).longValue()+1;
          for(var item:db.queryForList("SELECT release_id FROM dataset_item WHERE feedback_id=? ORDER BY release_id",id))
            db.update("INSERT INTO dataset_withdrawal(id,release_id,feedback_id,permission_revision,reason,created_at) VALUES(?,?,?,?,'PERMISSION_REVOKED',?)",Support.id(),item.get("release_id"),id,permission,System.currentTimeMillis());
        }
        db.update("UPDATE training_session SET version=version+1 WHERE id=?",sessionId);
        readCache.invalidateSessionAfterCommit(sessionId,((Number)current.get("version")).longValue()+1);
      }
      return detail(user,id);
    });
  }
  private void event(String id,String user,String type,Long before,long after,Object payload,long now) {
    db.update("INSERT INTO feedback_event(id,feedback_id,actor_id,event_type,from_version,to_version,payload,created_at) VALUES(?,?,?,?,?,?,?,?)",Support.id(),id,user,type,before,after,canonical(payload),now);
  }
  public Map<String,Object> list(String user,String sessionId,String turnId,String cursor,int limit) {
    if(limit<1 || limit>50)throw Support.bad("每页条数应为 1–50");
    if(sessionId!=null) {
      if(db.queryForList("SELECT id FROM training_session WHERE id=? AND user_id=?",sessionId,user).isEmpty())throw missing();
    }
    if(turnId!=null && (sessionId==null || db.queryForList("SELECT id FROM training_turn WHERE id=? AND session_id=?",turnId,sessionId).isEmpty()))throw missing();
    var args=new ArrayList<Object>();args.add(user);
    String sql="SELECT * FROM training_feedback WHERE user_id=?";
    if(sessionId!=null){sql+=" AND session_id=?";args.add(sessionId);}
    if(turnId!=null){sql+=" AND turn_id=?";args.add(turnId);}
    if(cursor!=null) {
      try {
        String[] parts=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|",-1);
        if(parts.length!=2 || !parts[1].matches("[a-f0-9-]{36}"))throw new IllegalArgumentException();
        long time=Long.parseLong(parts[0]); sql+=" AND (created_at<? OR (created_at=? AND id<?))";
        args.add(time);args.add(time);args.add(parts[1]);
      } catch(IllegalArgumentException e) { throw Support.bad("分页游标无效"); }
    }
    sql+=" ORDER BY created_at DESC,id DESC LIMIT ?";args.add(limit+1);
    var rows=db.queryForList(sql,args.toArray()); boolean more=rows.size()>limit;
    var page=rows.subList(0,Math.min(limit,rows.size()));
    var result=new LinkedHashMap<String,Object>();result.put("items",page.stream().map(this::summary).toList());
    var last=page.isEmpty()?null:page.getLast();
    result.put("nextCursor",!more?null:Base64.getUrlEncoder().withoutPadding().encodeToString((last.get("created_at")+"|"+last.get("id")).getBytes(StandardCharsets.UTF_8)));
    return result;
  }
}
