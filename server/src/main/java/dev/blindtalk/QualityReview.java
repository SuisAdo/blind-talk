package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 人工复核记录服务，连接用户反馈与样本发布，管理独立复核版本、幂等导入和重开。
 * 只保存维护者提交的声明与检查结果；工程样本声明不等于已完成真人采集或真实人工标注。
 */
@Service
public class QualityReview {
  public record Input(String requestId,String feedbackId,long expectedRevision,String sourceHash,
      String conclusion,String labelStatus,String reviewSource,String reason,
      boolean referenceChecked,boolean audioListened,boolean groupingChecked,
      String referenceText,Map<String,String> verdicts,List<String> allowedFollowupIds,
      Boolean semanticRepeat,String familyId) {}
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final Feedback feedback;
  private final ReadCache readCache;
  public QualityReview(JdbcTemplate db,TransactionTemplate tx,Feedback feedback,ReadCache readCache) {
    this.db=db;this.tx=tx;this.feedback=feedback;this.readCache=readCache;
  }

  static void required(String value,int max,String message) {
    if(value==null||value.isBlank()||value.length()>max)throw Support.bad(message);
  }
  static void slug(String value) {
    if(value==null||!value.matches("[A-Za-z0-9_-]{1,80}"))throw Support.bad("名称只能包含字母、数字、下划线和连字符，最长 80 位");
  }
  Map<String,Object> locked(String owner,String id) {
    var rows=db.queryForList("SELECT session_id FROM training_feedback WHERE id=? AND user_id=?",id,owner);
    if(rows.isEmpty())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,"反馈不存在");
    db.queryForMap("SELECT id FROM training_session WHERE id=? AND user_id=? FOR UPDATE",rows.getFirst().get("session_id"),owner);
    return db.queryForMap("SELECT * FROM training_feedback WHERE id=? AND user_id=? FOR UPDATE",id,owner);
  }
  JsonNode evidence(String id,String expected) {
    var saved=db.queryForMap("SELECT source_hash,payload FROM feedback_snapshot WHERE feedback_id=?",id);
    String payload=(String)saved.get("payload");
    if(!Objects.equals(expected,saved.get("source_hash"))||!Objects.equals(expected,Support.hash(payload)))throw Support.conflict("证据哈希不一致");
    var result=Support.read(payload,JsonNode.class);
    if(!Feedback.SCHEMA.equals(result.path("schemaVersion").asText()))throw Support.conflict("不支持的证据版本");
    return result;
  }

  public Map<String,Object> review(String owner,String reviewer,Input in) {
    required(reviewer,100,"复核者别名不能为空");
    if(in==null)throw Support.bad("缺少复核内容");
    required(in.requestId(),80,"缺少复核请求 ID");
    if(!in.requestId().matches("[A-Za-z0-9_-]{8,80}")||in.expectedRevision()<0)throw Support.bad("复核请求或版本无效");
    required(in.reason(),2000,"必须记录复核或重开理由");
    String fingerprint=Support.hash(Feedback.canonical(Map.of("reviewer",reviewer,"input",in)));
    return tx.execute(status->{
      var row=locked(owner,in.feedbackId());
      var old=db.queryForList("SELECT revision,request_hash FROM feedback_review WHERE feedback_id=? AND request_id=?",in.feedbackId(),in.requestId());
      if(!old.isEmpty()) {
        if(!fingerprint.equals(old.getFirst().get("request_hash")))throw Support.conflict("复核请求 ID 已用于不同内容");
        return Map.of("feedbackId",in.feedbackId(),"revision",old.getFirst().get("revision"),"replayed",true);
      }
      long revision=((Number)row.get("review_revision")).longValue();
      if(revision!=in.expectedRevision())throw Support.conflict("复核版本已变化，旧结论不会被覆盖");
      var snapshot=evidence(in.feedbackId(),in.sourceHash());
      validate(in,snapshot,revision);
      long version=((Number)row.get("version")).longValue(), now=System.currentTimeMillis();
      db.update("INSERT INTO feedback_review(id,feedback_id,revision,reviewer_alias,conclusion,label_status,payload,created_at,request_id,request_hash) VALUES(?,?,?,?,?,?,?,?,?,?)",
          Support.id(),in.feedbackId(),revision+1,reviewer,in.conclusion(),in.labelStatus(),Feedback.canonical(in),now,in.requestId(),fingerprint);
      if(db.update("UPDATE training_feedback SET review_revision=?,review_state=?,version=version+1 WHERE id=? AND review_revision=?",revision+1,in.conclusion(),in.feedbackId(),revision)!=1)throw Support.conflict("复核版本冲突");
      db.update("INSERT INTO feedback_event(id,feedback_id,actor_id,event_type,from_version,to_version,payload,created_at) VALUES(?,?,?,'REVIEW',?,?,?,?)",
          Support.id(),in.feedbackId(),owner,version,version+1,Feedback.canonical(Map.of("reviewer",reviewer,"revision",revision+1,"conclusion",in.conclusion(),"reason",in.reason())),now);
      String sessionId=(String)row.get("session_id");
      db.update("UPDATE training_session SET version=version+1 WHERE id=?",sessionId);
      readCache.invalidateSessionAfterCommit(sessionId,
          db.queryForObject("SELECT version FROM training_session WHERE id=?",Long.class,sessionId));
      return Map.of("feedbackId",in.feedbackId(),"revision",revision+1,"replayed",false);
    });
  }

  private static void validate(Input in,JsonNode snapshot,long previous) {
    if(in.conclusion()==null||!Set.of("PENDING","CONFIRMED","REJECTED","NEEDS_CONTEXT").contains(in.conclusion())
        ||in.labelStatus()==null||!Set.of("PROVISIONAL","HUMAN_REVIEWED","UNRESOLVED").contains(in.labelStatus())
        ||in.reviewSource()==null||!Set.of("SELF","INDEPENDENT","AI_ASSISTED").contains(in.reviewSource()))throw Support.bad("复核状态或来源无效");
    boolean human="HUMAN_REVIEWED".equals(in.labelStatus());
    if(human && ("AI_ASSISTED".equals(in.reviewSource())||!in.referenceChecked()||!in.groupingChecked()))throw Support.bad("人工标签需要明确的人工参照与来源分组核对声明");
    boolean decided=Set.of("CONFIRMED","REJECTED").contains(in.conclusion());
    if(human!=decided)throw Support.bad("确认或驳回必须有人工核对，未解决项不得发布");
    if("PENDING".equals(in.conclusion())&&(previous==0||!"UNRESOLVED".equals(in.labelStatus())))throw Support.bad("重开需已有复核及未解决状态");
    if(in.familyId()!=null&&!in.familyId().isBlank())slug(in.familyId());
    if(in.referenceText()!=null && in.referenceText().length()>20000)throw Support.bad("文字参照过长");
    if(!human)return;
    if(!snapshot.path("turn").path("audio_id").isNull()) {
      if(!in.audioListened())throw Support.bad("语音人工标注必须声明已回听");
      required(in.referenceText(),20000,"语音样本需要人工文字参照");
    }
    Set<String> checkpoints=new HashSet<>();snapshot.path("question").path("checkpoints").forEach(n->checkpoints.add(n.asText()));
    if(in.verdicts()==null || !in.verdicts().keySet().equals(checkpoints) || in.verdicts().values().stream().anyMatch(v->v==null||!Set.of("CORRECT","WRONG","MISSING","UNCERTAIN").contains(v)))throw Support.bad("标签必须按本题考查点完整对齐");
    Set<String> allowed=new HashSet<>();snapshot.path("question").path("probes").forEach(n->allowed.add(n.path("id").asText()));
    int asked=0;
    for(var prior:snapshot.path("history"))if("PROBE".equals(prior.path("kind").asText())){allowed.remove(prior.path("prompt_id").asText());asked++;}
    if("PROBE".equals(snapshot.path("turn").path("kind").asText())){allowed.remove(snapshot.path("turn").path("prompt_id").asText());asked++;}
    if(asked>=2)allowed.clear();
    allowed.add(snapshot.path("question").path("transfer").path("id").asText());
    if("TRANSFER".equals(snapshot.path("turn").path("kind").asText())){allowed.clear();allowed.add("complete");}
    if(in.allowedFollowupIds()==null||in.allowedFollowupIds().isEmpty()||new HashSet<>(in.allowedFollowupIds()).size()!=in.allowedFollowupIds().size()
        ||in.allowedFollowupIds().stream().anyMatch(id->id==null||!allowed.contains(id)))throw Support.bad("允许追问集合包含无效 ID");
  }

  public List<Map<String,Object>> exportQueue(String owner) {
    if(db.queryForList("SELECT id FROM app_user WHERE id=?",owner).isEmpty())throw Support.bad("预算/样本主体用户不存在");
    var result=new ArrayList<Map<String,Object>>();
    for(var row:db.queryForList("SELECT id FROM training_feedback WHERE user_id=? ORDER BY created_at,id LIMIT 100",owner)) {
      result.add(tx.execute(status->{
        var current=locked(owner,(String)row.get("id"));
        var detail=feedback.detail(owner,(String)row.get("id"));
        var item=new LinkedHashMap<String,Object>(); item.put("feedback",detail);
        long revision=((Number)current.get("review_revision")).longValue();
        String request="review-"+Support.hash(owner+":"+row.get("id")+":"+revision+":"+detail.get("sourceHash")).substring(0,32);
        item.put("reviewTemplate",new Input(request,(String)row.get("id"),revision,(String)detail.get("sourceHash"),"NEEDS_CONTEXT","PROVISIONAL","AI_ASSISTED","",false,false,false,null,Map.of(),List.of(),null,null));
        return item;
      }));
    }
    return result;
  }
}
