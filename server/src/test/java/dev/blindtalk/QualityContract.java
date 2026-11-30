package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.web.server.ResponseStatusException;

/**
 * 在反馈契约上扩展人工复核、不可变样本发布、撤回与恢复验证。
 * 标签明确为 ENGINEERING_FIXTURE 工程声明，不计作真人标注。
 */
abstract class QualityContract extends FeedbackContract {
  @Autowired QualityReview reviews;
  @TempDir Path qualityDir;
  record Case(String id,String hash,JsonNode snapshot) {}
  DatasetPublisher publisher(){return new DatasetPublisher(db,tx,reviews,storage,new QualityFiles(qualityDir.toString()));}
  Case sample(boolean permitted,String text,boolean audio) throws Exception {
    return sample(permitted,text,audio?new byte[]{1,2,3,4}:null);
  }
  Case sample(boolean permitted,String text,byte[] recording) throws Exception {
    var session=newSession();String audioId=null;
    if(recording!=null)audioId=storage.upload(user,new org.springframework.mock.web.MockMultipartFile("file","fixture.wav","audio/wav",recording),Support.id()).get("id");
    var job=training.submit(user,(String)session.get("id"),(String)session.get("current_turn"),Support.id(),0,recording!=null?null:text,audioId);
    if(recording!=null)assertThat(worker.saveTranscript(worker.claim((String)job.get("id")),text,1)).isTrue();
    assertThat(worker.complete(worker.claim((String)job.get("id")),new Providers.Diagnosis(List.of(new Providers.Finding("可见性与原子性","WRONG",text)),"mechanism","ENGINEERING_FIXTURE","fixture","v4"),1)).isTrue();
    return feedbackFor((String)session.get("id"),(String)session.get("current_turn"),permitted);
  }
  Case feedbackFor(String session,String turn,boolean permitted) {
    @SuppressWarnings("unchecked") var turns=(List<Map<String,Object>>)training.session(user,session).get("turns");
    var saved=turns.stream().filter(t->turn.equals(t.get("id"))).findFirst().orElseThrow();
    String target=(String)((Map<?,?>)saved.get("feedbackTargets")).get("DIAGNOSIS_DISPUTE");
    var value=feedback.submit(user,session,turn,new Feedback.Input(Support.id(),"DIAGNOSIS_DISPUTE",target,null,null,null,"ENGINEERING_FIXTURE",permitted)).feedback();
    return new Case((String)value.get("id"),(String)value.get("sourceHash"),(JsonNode)value.get("snapshot"));
  }
  QualityReview.Input human(Case c,long revision,String family) {
    var verdicts=new TreeMap<String,String>();c.snapshot().path("question").path("checkpoints").forEach(n->verdicts.put(n.asText(),"UNCERTAIN"));
    return new QualityReview.Input(Support.id(),c.id(),revision,c.hash(),"CONFIRMED","HUMAN_REVIEWED","SELF","ENGINEERING_FIXTURE: not a real human label",
        true,true,true,"ENGINEERING_FIXTURE reference must not enter model input",verdicts,List.of("mechanism"),false,family);
  }
  void reviewed(Case c){reviews.review(user,"fixture-reviewer-private",human(c,0,null));}
  Map<String,Object> prepared(DatasetPublisher p,Case c,String version) {
    return p.prepare(user,"fixture",version,List.of(new DatasetPublisher.Source(c.id(),1)),"fixture-maintainer");
  }
  void rejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
    assertThatThrownBy(action).isInstanceOf(ResponseStatusException.class);
  }

  @Test void reviewConcurrencyReplayAndReopeningNeverOverwriteEarlierVersions() throws Exception {
    var c=sample(true,"口述样本一",false);var a=human(c,0,null);var b=human(c,0,null);
    var barrier=new CyclicBarrier(2);
    try(var pool=Executors.newFixedThreadPool(2)) {
      Callable<Object> first=()->{barrier.await();try{return reviews.review(user,"fixture",a);}catch(ResponseStatusException e){return e.getStatusCode().value();}};
      Callable<Object> second=()->{barrier.await();try{return reviews.review(user,"fixture",b);}catch(ResponseStatusException e){return e.getStatusCode().value();}};
      var x=pool.submit(first);var y=pool.submit(second);var results=List.of(x.get(10,TimeUnit.SECONDS),y.get(10,TimeUnit.SECONDS));
      assertThat(results.stream().filter(v->v instanceof Map)).hasSize(1);assertThat(results).contains(409);
    }
    var winner=db.queryForMap("SELECT payload FROM feedback_review WHERE feedback_id=?",c.id());
    var in=Support.read((String)winner.get("payload"),QualityReview.Input.class);
    assertThat(reviews.review(user,"fixture",in).get("replayed")).isEqualTo(true);
    var reopen=new QualityReview.Input(Support.id(),c.id(),1,c.hash(),"PENDING","UNRESOLVED","SELF","ENGINEERING_FIXTURE reopen",false,false,false,null,Map.of(),List.of(),null,null);
    reviews.review(user,"fixture",reopen);
    rejected(()->reviews.review(user,"fixture",human(c,1,null)));
    reviews.review(user,"fixture",human(c,2,null));
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_review WHERE feedback_id=?",Integer.class,c.id())).isEqualTo(3);
    assertThat(db.queryForObject("SELECT permission_revision FROM training_feedback WHERE id=?",Long.class,c.id())).isZero();
    assertThat(db.queryForObject("SELECT source_hash FROM feedback_snapshot WHERE feedback_id=?",String.class,c.id())).isEqualTo(c.hash());
  }

  @Test void aiOrUncheckedLabelsCannotBePromotedOrPublished() throws Exception {
    var c=sample(true,"样本二",false);var h=human(c,0,null);
    var ai=new QualityReview.Input(h.requestId(),c.id(),0,c.hash(),h.conclusion(),h.labelStatus(),"AI_ASSISTED",h.reason(),true,false,true,null,h.verdicts(),h.allowedFollowupIds(),null,null);
    rejected(()->reviews.review(user,"fixture",ai));
    var unchecked=new QualityReview.Input(h.requestId(),c.id(),0,c.hash(),h.conclusion(),h.labelStatus(),"SELF",h.reason(),false,false,true,null,h.verdicts(),h.allowedFollowupIds(),null,null);
    rejected(()->reviews.review(user,"fixture",unchecked));
    var invalidNext=new QualityReview.Input(h.requestId(),c.id(),0,c.hash(),h.conclusion(),h.labelStatus(),"SELF",h.reason(),true,false,true,null,h.verdicts(),List.of("complete"),null,null);
    rejected(()->reviews.review(user,"fixture",invalidNext));
    reviews.review(user,"fixture",new QualityReview.Input(Support.id(),c.id(),0,c.hash(),"NEEDS_CONTEXT","PROVISIONAL","AI_ASSISTED","ENGINEERING_FIXTURE provisional",false,false,false,null,Map.of(),List.of(),null,null));
    rejected(()->prepared(publisher(),c,"v1"));
    assertThat(db.queryForObject("SELECT COUNT(*) FROM dataset_release WHERE owner_id=?",Integer.class,user)).isZero();
  }

  @Test void publicationRequiresPermissionAndSeparatesReferenceFromOriginalInput() throws Exception {
    var c=sample(false,"原始回答不是人工参照",false);reviewed(c);var p=publisher();
    rejected(()->prepared(p,c,"v1"));
    var f=feedback.detail(user,c.id());feedback.permission(user,c.id(),new Feedback.Permission(((Number)f.get("version")).longValue(),true));
    var release=prepared(p,c,"v1");String id=(String)release.get("releaseId");p.publish(user,id);
    var item=p.readPublished(user,id).path("cases").get(0);
    assertThat(item.path("input").path("answer").asText()).isEqualTo("原始回答不是人工参照");
    assertThat(item.path("input").has("labels")).isFalse();assertThat(item.path("input").has("diagnosis")).isFalse();
    assertThat(item.path("labels").path("referenceText").asText()).contains("must not enter");
    rejected(()->p.prepare("another-user","fixture","v1",List.of(new DatasetPublisher.Source(c.id(),1)),"fixture"));
    rejected(()->p.prepare(user,"fixture","v2",List.of(new DatasetPublisher.Source(c.id(),1),new DatasetPublisher.Source(c.id(),1)),"fixture"));
  }

  @Test void preparedReleaseResumesFromFrozenBytesAndDetectsTampering() throws Exception {
    var c=sample(true,"样本四",false);reviewed(c);var p=publisher();var r=prepared(p,c,"v1");String id=(String)r.get("releaseId");
    Path file=p.materialize(user,id);byte[] bytes=Files.readAllBytes(file);
    assertThat(db.queryForObject("SELECT state FROM dataset_release WHERE id=?",String.class,id)).isEqualTo("PUBLISHING");
    rejected(()->p.readPublished(user,id));
    var restarted=publisher();assertThat(restarted.publish(user,id).get("state")).isEqualTo("PUBLISHED");
    assertThat(Files.readAllBytes(file)).isEqualTo(bytes);
    assertThat(prepared(restarted,c,"v1").get("releaseId")).isEqualTo(id);
    rejected(()->p.prepare(user,"fixture","v1",List.of(new DatasetPublisher.Source(c.id(),1)),"other-publisher"));
    Files.writeString(file,"corrupted fixture");
    rejected(()->p.readPublished(user,id));
    assertThatThrownBy(()->p.publish(user,id)).isInstanceOf(java.io.IOException.class);
    assertThat(Files.readString(file)).isEqualTo("corrupted fixture");
  }

  @Test void exportFailureLeavesPublishingAndCanResumeWithoutRefreezing() throws Exception {
    var c=sample(true,"样本五",false);reviewed(c);var p=publisher();var r=prepared(p,c,"v1");String id=(String)r.get("releaseId");
    Path directory=new QualityFiles(qualityDir.toString()).path((String)r.get("manifestPath")).getParent();
    Files.createDirectories(directory.getParent());Files.writeString(directory,"fixture obstruction");
    assertThatThrownBy(()->p.publish(user,id)).isInstanceOf(java.io.IOException.class);
    assertThat(db.queryForObject("SELECT state FROM dataset_release WHERE id=?",String.class,id)).isEqualTo("PUBLISHING");
    Files.delete(directory);assertThat(p.publish(user,id).get("manifestHash")).isEqualTo(r.get("manifestHash"));
    assertThat(db.queryForObject("SELECT COUNT(*) FROM dataset_release WHERE owner_id=?",Integer.class,user)).isEqualTo(1);
  }

  @Test void permissionWithdrawalBlocksPendingAndPublishedUseWithoutRewritingManifest() throws Exception {
    var c=sample(true,"样本六",false);reviewed(c);var p=publisher();var r=prepared(p,c,"v1");String first=(String)r.get("releaseId");
    Path file=p.materialize(user,first);byte[] original=Files.readAllBytes(file);
    var detail=feedback.detail(user,c.id());feedback.permission(user,c.id(),new Feedback.Permission(((Number)detail.get("version")).longValue(),false));
    rejected(()->p.publish(user,first));assertThat(Files.readAllBytes(file)).isEqualTo(original);
    detail=feedback.detail(user,c.id());feedback.permission(user,c.id(),new Feedback.Permission(((Number)detail.get("version")).longValue(),true));
    rejected(()->p.publish(user,first));
    var second=prepared(p,c,"v2");String id=(String)second.get("releaseId");p.publish(user,id);
    Path secondFile=new QualityFiles(qualityDir.toString()).path((String)second.get("manifestPath"));byte[] frozen=Files.readAllBytes(secondFile);
    detail=feedback.detail(user,c.id());feedback.permission(user,c.id(),new Feedback.Permission(((Number)detail.get("version")).longValue(),false));
    rejected(()->p.readPublished(user,id));assertThat(p.exportWithdrawals(user,id).get("withdrawalCount")).isEqualTo(1);
    assertThat(Files.readAllBytes(secondFile)).isEqualTo(frozen);
    assertThat(db.queryForObject("SELECT state FROM dataset_release WHERE id=?",String.class,id)).isEqualTo("PUBLISHED");
  }

  @Test void connectedOriginGroupsDoNotLeakAcrossDevelopmentAndHoldout() throws Exception {
    var a=sample(true,"来源A",false);
    var b=feedbackFor(a.snapshot().path("sessionId").asText(),a.snapshot().path("turnId").asText(),true);
    var c=sample(true,"来源B",false);
    reviews.review(user,"fixture",human(a,0,null));reviews.review(user,"fixture",human(b,0,"bridge"));reviews.review(user,"fixture",human(c,0,"bridge"));
    var p=publisher();var r=p.prepare(user,"groups","v1",List.of(new DatasetPublisher.Source(a.id(),1),new DatasetPublisher.Source(b.id(),1),new DatasetPublisher.Source(c.id(),1)),"fixture");
    p.publish(user,(String)r.get("releaseId"));var cases=p.readPublished(user,(String)r.get("releaseId")).path("cases");
    Set<String> groups=new HashSet<>(),splits=new HashSet<>();cases.forEach(n->{groups.add(n.path("groupKey").asText());splits.add(n.path("split").asText());});
    assertThat(groups).hasSize(1);assertThat(splits).hasSize(1);
  }

  @Test void voiceReferenceRequiresListeningAndObjectContentMustMatch() throws Exception {
    var c=sample(true,"工程录音转写",true);var h=human(c,0,null);
    var notListened=new QualityReview.Input(h.requestId(),c.id(),0,c.hash(),h.conclusion(),h.labelStatus(),h.reviewSource(),h.reason(),true,false,true,h.referenceText(),h.verdicts(),h.allowedFollowupIds(),false,null);
    rejected(()->reviews.review(user,"fixture",notListened));reviewed(c);
    var p=publisher();var r=prepared(p,c,"v1");String id=(String)r.get("releaseId");p.publish(user,id);
    var metadata=training.owned("audio_file",c.snapshot().path("turn").path("audio_id").asText(),user);
    Path audioFile=Path.of(context.getEnvironment().getRequiredProperty("blind.storage-dir")).resolve((String)metadata.get("object_key"));
    byte[] original=Files.readAllBytes(audioFile);
    try{Files.write(audioFile,new byte[]{9});rejected(()->p.readPublished(user,id));}finally{Files.write(audioFile,original);}
  }

  @Test void newReviewBlocksNewUseButPreservesPublishedHistoryAndPermissionRevision() throws Exception {
    var c=sample(true,"样本九",false);reviewed(c);var p=publisher();var r=prepared(p,c,"v1");String id=(String)r.get("releaseId");p.publish(user,id);
    String manifest=db.queryForObject("SELECT manifest_payload FROM dataset_release WHERE id=?",String.class,id);
    reviews.review(user,"fixture",human(c,1,null));
    rejected(()->p.readPublished(user,id));
    assertThat(db.queryForObject("SELECT permission_revision FROM training_feedback WHERE id=?",Long.class,c.id())).isZero();
    assertThat(db.queryForObject("SELECT COUNT(*) FROM dataset_withdrawal WHERE release_id=?",Integer.class,id)).isZero();
    assertThat(db.queryForObject("SELECT manifest_payload FROM dataset_release WHERE id=?",String.class,id)).isEqualTo(manifest);
  }

  @Test void localCliExportsProvisionalTemplatesAndImportsWithoutCallingProviders() throws Exception {
    var c=sample(true,"CLI 工程样本",false);var p=publisher();var files=new QualityFiles(qualityDir.toString());
    int calls=db.queryForObject("SELECT COUNT(*) FROM provider_call",Integer.class);
    new QualityCli(reviews,p,files,"export-feedback",user,"queue.json","","").run(new DefaultApplicationArguments());
    byte[] originalQueue=files.read("queue.json");
    new QualityCli(reviews,p,files,"export-feedback",user,"queue.json","","").run(new DefaultApplicationArguments());
    assertThat(files.read("queue.json")).isEqualTo(originalQueue);
    var queue=Support.read(new String(files.read("queue.json"),StandardCharsets.UTF_8),JsonNode.class);
    assertThat(queue.path("items").size()).isEqualTo(1);
    assertThat(queue.path("items").get(0).path("reviewTemplate").path("labelStatus").asText()).isEqualTo("PROVISIONAL");
    files.immutable("labels.json",Support.json(List.of(human(c,0,null))).getBytes(StandardCharsets.UTF_8));
    var cli=new QualityCli(reviews,p,files,"import-reviews",user,"labels.json","fixture-reviewer-private","");
    cli.run(new DefaultApplicationArguments());cli.run(new DefaultApplicationArguments());
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_review WHERE feedback_id=?",Integer.class,c.id())).isEqualTo(1);
    assertThat(Support.json(feedback.detail(user,c.id()))).doesNotContain("fixture-reviewer-private");
    assertThat(feedback.detail(user,c.id()).get("conclusion")).isNotNull();
    files.immutable("publish.json",Support.json(new QualityCli.Publication("cli-fixture","v1","fixture",List.of(new DatasetPublisher.Source(c.id(),1)))).getBytes(StandardCharsets.UTF_8));
    new QualityCli(reviews,p,files,"publish",user,"publish.json","","").run(new DefaultApplicationArguments());
    String release=db.queryForObject("SELECT id FROM dataset_release WHERE owner_id=? AND dataset_key='cli-fixture'",String.class,user);
    new QualityCli(reviews,p,files,"verify",user,"","",release).run(new DefaultApplicationArguments());
    var another=sample(true,"CLI 部分成功样本",false);
    // First row commits, stale second row fails; replay must not duplicate the first review.
    files.immutable("partial.json",Support.json(List.of(human(another,0,null),human(c,0,null))).getBytes(StandardCharsets.UTF_8));
    var partial=new QualityCli(reviews,p,files,"import-reviews",user,"partial.json","fixture-reviewer-private","");
    rejected(()->partial.run(new DefaultApplicationArguments()));
    rejected(()->partial.run(new DefaultApplicationArguments()));
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_review WHERE feedback_id=?",Integer.class,another.id())).isEqualTo(1);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM provider_call",Integer.class)).isEqualTo(calls);
    assertThatThrownBy(()->files.read("../outside.json")).isInstanceOf(java.io.IOException.class);
  }

  @Test void publicationAndPermissionRevocationRaceAlwaysEndsWithUseBlocked() throws Exception {
    var c=sample(true,"并发发布与撤回",false);reviewed(c);var p=publisher();var r=prepared(p,c,"v1");String id=(String)r.get("releaseId");
    long version=((Number)feedback.detail(user,c.id()).get("version")).longValue();var barrier=new CyclicBarrier(2);
    try(var pool=Executors.newFixedThreadPool(2)) {
      var publication=pool.submit(()->{barrier.await();try{return p.publish(user,id).get("state");}catch(ResponseStatusException e){return e.getStatusCode().value();}});
      var withdrawal=pool.submit(()->{barrier.await();return feedback.permission(user,c.id(),new Feedback.Permission(version,false));});
      assertThat(publication.get(15,TimeUnit.SECONDS)).isIn("PUBLISHED",409);
      assertThat(withdrawal.get(15,TimeUnit.SECONDS).get("allowEvaluation")).isEqualTo(false);
    }
    rejected(()->p.readPublished(user,id));
    assertThat(db.queryForObject("SELECT manifest_hash FROM dataset_release WHERE id=?",String.class,id)).isEqualTo(r.get("manifestHash"));
    assertThat(db.queryForObject("SELECT COUNT(*) FROM dataset_withdrawal WHERE release_id=?",Integer.class,id)).isEqualTo(1);
  }

  @Test void v5PermissionHistoryBackfillsIndependentRevisionsOnUpgrade() throws Exception {
    String suffix=Support.id().replace("-","");
    String url="jdbc:h2:mem:quality_upgrade_"+suffix+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",username="sa",password="";
    try(var connection=db.getDataSource().getConnection()) {
      if(connection.getMetaData().getURL().startsWith("jdbc:mysql:")) {
        var mysql=MySqlTrainingTest.MYSQL;String schema="quality_upgrade_"+suffix;
        var admin=new org.springframework.jdbc.datasource.DriverManagerDataSource(mysql.getJdbcUrl(),"root",mysql.getPassword());
        new org.springframework.jdbc.core.JdbcTemplate(admin).execute("CREATE DATABASE "+schema);
        url=mysql.getJdbcUrl().replace("/"+mysql.getDatabaseName(),"/"+schema);username="root";password=mysql.getPassword();
      }
    }
    var source=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,username,password);
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").target("5").load().migrate();
    var old=new org.springframework.jdbc.core.JdbcTemplate(source);
    old.update("INSERT INTO app_user(id,username,password_hash) VALUES('old','old','fixture')");
    old.update("INSERT INTO training_session(id,user_id,question_id,status,current_turn,version,created_at) VALUES('s','old','volatile-v1','COMPLETED','t',9,1)");
    old.update("INSERT INTO training_turn(id,session_id,turn_number,kind,prompt_id,prompt_text,reference_text,transcript,created_at) VALUES('t','s',1,'MAIN','main','p','r','原文',1)");
    old.update("INSERT INTO training_feedback(id,user_id,session_id,turn_id,request_id,request_hash,type,target_hash,evaluation_permission,version,created_at) VALUES('f','old','s','t','old-request',?,'DIAGNOSIS_DISPUTE',?,false,2,1)","0".repeat(64),"1".repeat(64));
    old.update("INSERT INTO feedback_snapshot(feedback_id,schema_version,source_hash,payload) VALUES('f',?,?,?)",Feedback.SCHEMA,Support.hash("{}"),"{}");
    for(int i=0;i<3;i++)old.update("INSERT INTO feedback_event(id,feedback_id,actor_id,event_type,from_version,to_version,payload,created_at) VALUES(?,'f','old',?,?,?,?,1)","e"+i,i==0?"CREATED":"EVALUATION_PERMISSION",i==0?null:i-1,i,"{}");
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    assertThat(old.queryForObject("SELECT permission_revision FROM training_feedback WHERE id='f'",Long.class)).isEqualTo(2);
    assertThat(old.queryForObject("SELECT review_revision FROM training_feedback WHERE id='f'",Long.class)).isZero();
    assertThat(old.queryForObject("SELECT version FROM training_feedback WHERE id='f'",Long.class)).isEqualTo(2);
    assertThat(old.queryForObject("SELECT payload FROM feedback_snapshot WHERE feedback_id='f'",String.class)).isEqualTo("{}");
    assertThat(old.queryForObject("SELECT version FROM training_session WHERE id='s'",Long.class)).isEqualTo(9);
  }
}
