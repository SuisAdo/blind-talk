package dev.blindtalk;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 将已复核且获准使用的反馈冻结为版本化评测样本。
 * 连接 QualityReview 和 EvaluationLedger：数据库固定清单，文件只作不可变导出；发布就绪、撤回和恢复分开管理。
 */
@Service
public class DatasetPublisher {
  public record Source(String feedbackId,long reviewRevision) {}
  public static final String SCHEMA="quality-dataset-v1";
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final QualityReview reviews;
  private final AudioStorage audio;
  private final QualityFiles files;
  public DatasetPublisher(JdbcTemplate db,TransactionTemplate tx,QualityReview reviews,AudioStorage audio,QualityFiles files) {
    this.db=db;this.tx=tx;this.reviews=reviews;this.audio=audio;this.files=files;
  }
  private Map<String,Object> owned(String owner,String id) {
    var rows=db.queryForList("SELECT * FROM dataset_release WHERE id=? AND owner_id=?",id,owner);
    if(rows.isEmpty())throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,"数据版本不存在");
    return rows.getFirst();
  }
  private Map<String,Map<String,Object>> lockSources(String owner,List<String> ids) {
    var sessions=new TreeSet<String>();
    for(String id:ids) {
      var rows=db.queryForList("SELECT session_id FROM training_feedback WHERE id=? AND user_id=?",id,owner);
      if(rows.isEmpty())throw Support.bad("样本反馈不存在或不属于本用户");
      sessions.add((String)rows.getFirst().get("session_id"));
    }
    // All paths use session -> feedback -> release, never release -> feedback.
    for(String id:sessions)db.queryForMap("SELECT id FROM training_session WHERE id=? AND user_id=? FOR UPDATE",id,owner);
    var result=new TreeMap<String,Map<String,Object>>();
    for(String id:new TreeSet<>(ids))result.put(id,db.queryForMap("SELECT * FROM training_feedback WHERE id=? AND user_id=? FOR UPDATE",id,owner));
    return result;
  }
  private static void eligible(Map<String,Object> feedback,long revision,long permission) {
    if(!Boolean.TRUE.equals(feedback.get("evaluation_permission")))throw Support.conflict("样本未获评测许可或许可已撤回");
    if(((Number)feedback.get("permission_revision")).longValue()!=permission)throw Support.conflict("许可版本已变化，需要新发布版本");
    if(((Number)feedback.get("review_revision")).longValue()!=revision || !Set.of("CONFIRMED","REJECTED").contains(feedback.get("review_state")))
      throw Support.conflict("复核已变化或尚未解决，需要核对后重新发布");
  }

  public Map<String,Object> prepare(String owner,String key,String version,List<Source> sources,String publisher) {
    QualityReview.slug(owner);QualityReview.slug(key);QualityReview.slug(version);QualityReview.required(publisher,100,"缺少发布者别名");
    if(sources==null||sources.isEmpty()||sources.size()>100)throw Support.bad("每批发布 1–100 个已复核样本");
    if(sources.stream().anyMatch(s->s==null||s.feedbackId()==null||s.reviewRevision()<1))throw Support.bad("样本引用无效");
    var ordered=sources.stream().sorted(Comparator.comparing(Source::feedbackId)).toList();
    if(ordered.stream().anyMatch(s->s.feedbackId()==null||s.reviewRevision()<1)||ordered.stream().map(Source::feedbackId).distinct().count()!=ordered.size())throw Support.bad("样本 ID 重复或复核版本无效");
    String fingerprint=Support.hash(Feedback.canonical(Map.of("owner",owner,"dataset",key,"version",version,"sources",ordered,"publisher",publisher)));
    try {
      return tx.execute(status->{
        var existing=db.queryForList("SELECT * FROM dataset_release WHERE owner_id=? AND dataset_key=? AND version_name=?",owner,key,version);
        if(!existing.isEmpty()) {
          if(!fingerprint.equals(existing.getFirst().get("request_hash")))throw Support.conflict("此数据版本已固定，修改内容必须使用新版本");
          return summary(existing.getFirst());
        }
        var locked=lockSources(owner,ordered.stream().map(Source::feedbackId).toList());
        var cases=new ArrayList<Map<String,Object>>();
        for(var source:ordered) {
          var row=locked.get(source.feedbackId());long permission=((Number)row.get("permission_revision")).longValue();
          eligible(row,source.reviewRevision(),permission);
          var review=db.queryForMap("SELECT * FROM feedback_review WHERE feedback_id=? AND revision=?",source.feedbackId(),source.reviewRevision());
          if(!"HUMAN_REVIEWED".equals(review.get("label_status")))throw Support.conflict("未经人工核对的标签不可发布");
          var saved=db.queryForMap("SELECT source_hash FROM feedback_snapshot WHERE feedback_id=?",source.feedbackId());
          var evidence=reviews.evidence(source.feedbackId(),(String)saved.get("source_hash"));
          var labels=Support.read((String)review.get("payload"),QualityReview.Input.class);
          if(!labels.referenceChecked()||!labels.groupingChecked()||"AI_ASSISTED".equals(labels.reviewSource()))throw Support.conflict("人工复核来源或声明不完整");
          if(!evidence.path("turn").path("audio_id").isNull() && !evidence.path("audio").path("content_hash").asText().matches("[a-f0-9]{64}"))throw Support.conflict("录音缺少可信内容哈希，不能发布");
          var input=new LinkedHashMap<String,Object>();
          input.put("questionVersion",evidence.path("questionVersion"));input.put("question",evidence.path("question"));
          input.put("prompt",evidence.path("turn").path("prompt_text"));input.put("reference",evidence.path("turn").path("reference_text"));
          input.put("kind",evidence.path("turn").path("kind"));input.put("answer",evidence.path("turn").path("transcript"));
          input.put("history",evidence.path("history"));
          var item=new LinkedHashMap<String,Object>();
          item.put("caseId",source.feedbackId()+"-r"+source.reviewRevision());item.put("feedbackId",source.feedbackId());
          item.put("reviewRevision",source.reviewRevision());item.put("permissionRevision",permission);
          item.put("sourceHash",saved.get("source_hash"));item.put("inputHash",Support.hash(Feedback.canonical(input)));
          item.put("input",input);item.put("evidence",evidence);item.put("labels",labels);item.put("reviewerAlias",review.get("reviewer_alias"));
          item.put("sourceType",evidence.path("turn").path("audio_id").isNull()?"TEXT":"AUDIO");
          cases.add(item);
        }
        group(cases);
        var manifest=new LinkedHashMap<String,Object>();
        manifest.put("schemaVersion",SCHEMA);manifest.put("datasetId",key);manifest.put("version",version);manifest.put("ownerId",owner);manifest.put("publisherAlias",publisher);
        manifest.put("groupingPolicy","connected-origins-exact-text-and-declared-family-v1");manifest.put("splitSeed",20261111);manifest.put("cases",cases);
        String payload=Feedback.canonical(manifest);
        if(payload.getBytes(StandardCharsets.UTF_8).length>10_000_000)throw Support.bad("发布清单过大，请分批");
        String id=Support.id();long now=System.currentTimeMillis();
        db.update("INSERT INTO dataset_release(id,owner_id,dataset_key,version_name,request_hash,manifest_hash,manifest_payload,state,created_at) VALUES(?,?,?,?,?,?,?,'PUBLISHING',?)",id,owner,key,version,fingerprint,Support.hash(payload),payload,now);
        for(var item:cases)db.update("INSERT INTO dataset_item(release_id,feedback_id,review_revision,permission_revision,source_hash,input_hash,group_key,split_name) VALUES(?,?,?,?,?,?,?,?)",id,item.get("feedbackId"),item.get("reviewRevision"),item.get("permissionRevision"),item.get("sourceHash"),item.get("inputHash"),item.get("groupKey"),item.get("split"));
        return summary(owned(owner,id));
      });
    }catch(DuplicateKeyException e) {
      var row=db.queryForMap("SELECT * FROM dataset_release WHERE owner_id=? AND dataset_key=? AND version_name=?",owner,key,version);
      if(!fingerprint.equals(row.get("request_hash")))throw Support.conflict("版本并发发布内容冲突");return summary(row);
    }
  }

  private static int find(int[] parent,int i){while(parent[i]!=i){parent[i]=parent[parent[i]];i=parent[i];}return i;}
  private static void group(List<Map<String,Object>> cases) {
    int[] parent=new int[cases.size()];for(int i=0;i<parent.length;i++)parent[i]=i;
    var seen=new HashMap<String,Integer>();var keys=new ArrayList<Set<String>>();
    for(int i=0;i<cases.size();i++) {
      var item=cases.get(i);var evidence=(JsonNode)item.get("evidence");var labels=(QualityReview.Input)item.get("labels");
      var origins=new TreeSet<String>();origins.add("session:"+evidence.path("sessionId").asText());
      origins.add("text:"+Support.hash(evidence.path("questionVersion").asText()+":"+evidence.path("turn").path("transcript").asText()));
      if(!evidence.path("turn").path("audio_id").isNull())origins.add("audio:"+evidence.path("audio").path("content_hash").asText());
      if(labels.familyId()!=null&&!labels.familyId().isBlank())origins.add("family:"+labels.familyId());
      keys.add(origins);
      for(String key:origins){Integer other=seen.putIfAbsent(key,i);if(other!=null)parent[find(parent,i)]=find(parent,other);}
    }
    var groups=new HashMap<Integer,Set<String>>();
    for(int i=0;i<cases.size();i++)groups.computeIfAbsent(find(parent,i),k->new TreeSet<>()).addAll(keys.get(i));
    for(int i=0;i<cases.size();i++) {
      String group=Support.hash(Feedback.canonical(groups.get(find(parent,i))));
      String split=Long.parseUnsignedLong(Support.hash("20261111:"+group).substring(0,8),16)%10<7?"DEVELOPMENT":"HOLDOUT";
      cases.get(i).put("groupKey",group);cases.get(i).put("split",split);
    }
  }
  private JsonNode manifest(Map<String,Object> row) {
    String payload=(String)row.get("manifest_payload");
    if(!Support.hash(payload).equals(row.get("manifest_hash")))throw Support.conflict("数据库冻结清单哈希不一致");
    var result=Support.read(payload,JsonNode.class);
    if(!SCHEMA.equals(result.path("schemaVersion").asText()))throw Support.conflict("不支持的数据清单版本");return result;
  }
  private void authorize(String owner,String id) {
    tx.executeWithoutResult(status->{
      owned(owner,id);
      var items=db.queryForList("SELECT * FROM dataset_item WHERE release_id=? ORDER BY feedback_id",id);
      var locked=lockSources(owner,items.stream().map(i->(String)i.get("feedback_id")).toList());
      db.queryForMap("SELECT id FROM dataset_release WHERE id=? AND owner_id=? FOR UPDATE",id,owner);
      for(var item:items) {
        eligible(locked.get(item.get("feedback_id")),((Number)item.get("review_revision")).longValue(),((Number)item.get("permission_revision")).longValue());
        reviews.evidence((String)item.get("feedback_id"),(String)item.get("source_hash"));
      }
      if(db.queryForObject("SELECT COUNT(*) FROM dataset_withdrawal WHERE release_id=?",Integer.class,id)>0)throw Support.conflict("此版本包含已撤回样本，不可继续使用");
    });
  }
  /** Joins the caller's short transaction; never reads file/audio bytes under these locks. */
  void authorizeUse(String owner,String id) {
    authorize(owner,id);
    if(!"PUBLISHED".equals(owned(owner,id).get("state")))throw Support.conflict("数据版本尚未发布就绪");
  }
  /** Audit can describe an ineligible release; locks follow the same order as paid authorization. */
  boolean lockAudit(String owner,String id) {
    var row=owned(owner,id);var items=db.queryForList("SELECT * FROM dataset_item WHERE release_id=? ORDER BY feedback_id",id);
    var locked=lockSources(owner,items.stream().map(i->(String)i.get("feedback_id")).toList());
    db.queryForMap("SELECT id FROM dataset_release WHERE id=? AND owner_id=? FOR UPDATE",id,owner);
    if(!"PUBLISHED".equals(row.get("state"))||db.queryForObject("SELECT COUNT(*) FROM dataset_withdrawal WHERE release_id=?",Integer.class,id)>0)return false;
    for(var item:items) {
      try{eligible(locked.get(item.get("feedback_id")),((Number)item.get("review_revision")).longValue(),((Number)item.get("permission_revision")).longValue());}
      catch(org.springframework.web.server.ResponseStatusException e){return false;}
    }
    return true;
  }
  private String relative(Map<String,Object> row) {
    String owner=(String)row.get("owner_id"),key=(String)row.get("dataset_key"),version=(String)row.get("version_name");
    QualityReview.slug(owner);QualityReview.slug(key);QualityReview.slug(version);
    return "datasets/"+owner+"/"+key+"/"+version+"/manifest.json";
  }
  private void verifyAudio(String owner,JsonNode manifest) throws Exception {
    for(var item:manifest.path("cases")) {
      var evidence=item.path("evidence");var id=evidence.path("turn").path("audio_id");
      if(id.isNull())continue;
      var digest=MessageDigest.getInstance("SHA-256");
      try(var stream=audio.open(owner,id.asText())) {
        byte[] bytes=new byte[8192];int n;while((n=stream.read(bytes))!=-1)digest.update(bytes,0,n);
      }
      if(!HexFormat.of().formatHex(digest.digest()).equals(evidence.path("audio").path("content_hash").asText()))throw Support.conflict("录音实际内容与冻结哈希不一致");
    }
  }
  public Path materialize(String owner,String id) throws Exception {
    var row=owned(owner,id);authorize(owner,id);var manifest=manifest(row);verifyAudio(owner,manifest);
    return files.immutable(relative(row),((String)row.get("manifest_payload")).getBytes(StandardCharsets.UTF_8));
  }
  public Map<String,Object> publish(String owner,String id) throws Exception {
    materialize(owner,id);
    return tx.execute(status->{
      // Nested REQUIRED transaction retains every eligibility lock until the readiness commit.
      authorize(owner,id);
      db.update("UPDATE dataset_release SET state='PUBLISHED',published_at=? WHERE id=? AND state='PUBLISHING'",System.currentTimeMillis(),id);
      return summary(owned(owner,id));
    });
  }
  public JsonNode readPublished(String owner,String id) throws Exception {
    var row=owned(owner,id);
    if(!"PUBLISHED".equals(row.get("state")))throw Support.conflict("数据版本尚未发布就绪");
    authorize(owner,id);var saved=manifest(row);
    byte[] data=files.read(relative(row));
    if(!Arrays.equals(data,((String)row.get("manifest_payload")).getBytes(StandardCharsets.UTF_8)))throw Support.conflict("导出文件与冻结清单不一致");
    verifyAudio(owner,saved);authorize(owner,id);return saved;
  }
  public Map<String,Object> exportWithdrawals(String owner,String id) throws IOException {
    var row=owned(owner,id);String base=relative(row).replace("manifest.json","");
    var withdrawals=db.queryForList("SELECT id,feedback_id,permission_revision,reason,created_at FROM dataset_withdrawal WHERE release_id=? ORDER BY created_at,id",id);
    for(var item:withdrawals)files.immutable(base+"withdrawals/"+item.get("id")+".json",Feedback.canonical(item).getBytes(StandardCharsets.UTF_8));
    return Map.of("releaseId",id,"withdrawalCount",withdrawals.size());
  }
  private Map<String,Object> summary(Map<String,Object> row) {
    var manifest=manifest(row);var counts=new TreeMap<String,Long>();
    manifest.path("cases").forEach(item->counts.merge(item.path("split").asText(),1L,Long::sum));
    return Map.of("releaseId",row.get("id"),"state",row.get("state"),"manifestHash",row.get("manifest_hash"),"manifestPath",relative(row),"caseCount",manifest.path("cases").size(),"splitCounts",counts);
  }
}
