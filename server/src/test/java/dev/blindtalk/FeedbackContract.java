package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

/**
 * 在训练契约上扩展反馈与证据快照的并发、幂等、许可及越权验证。
 * 同一组断言随契约继承链分别运行于 H2 和真实 MySQL。
 */
abstract class FeedbackContract extends TrainingContract {
  @Autowired Feedback feedback;
  @Autowired WebApplicationContext context;
  record Evidence(String session,String turn,String job,String text) {}
  private Evidence evidence(boolean audio,boolean completed,String text) {
    var session=newSession();String audioId=null;
    if(audio) {
      audioId=Support.id();
      db.update("INSERT INTO audio_file(id,user_id,object_key,content_type,size_bytes,created_at) VALUES(?,?,?,'audio/wav',4,?)",audioId,user,"fixture",System.currentTimeMillis());
    }
    var job=training.submit(user,(String)session.get("id"),(String)session.get("current_turn"),Support.id(),0,audio?null:text,audioId);
    if(audio)assertThat(worker.saveTranscript(worker.claim((String)job.get("id")),text,1)).isTrue();
    var result=new Evidence((String)session.get("id"),(String)session.get("current_turn"),(String)job.get("id"),text);
    if(completed)finish(result);
    return result;
  }
  private void finish(Evidence e) {
    assertThat(worker.complete(worker.claim(e.job()),new Providers.Diagnosis(
        List.of(new Providers.Finding("可见性与原子性","WRONG",e.text())),"mechanism","请解释执行过程","fixture","diagnose-v4"),1)).isTrue();
  }
  private String target(Evidence e,String type) {
    var session=training.session(user,e.session());
    @SuppressWarnings("unchecked") var turns=(List<Map<String,Object>>)session.get("turns");
    return ((Map<?,?>)turns.stream().filter(t->t.get("id").equals(e.turn())).findFirst().orElseThrow().get("feedbackTargets")).get(type).toString();
  }
  private Feedback.Input input(Evidence e,String type,boolean permission) {
    return new Feedback.Input(Support.id(),type,target(e,type),null,null,"建议再核对原话","这道追问已经解释过",permission);
  }
  private Map<String,Object> create(Evidence e,Feedback.Input input) {return feedback.submit(user,e.session(),e.turn(),input).feedback();}
  private void conflict(Runnable action) {
    assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
  }

  @Test void evidenceAndPermissionRemainIndependentOfRequestReplay() {
    var e=evidence(true,false,"两个县程都读到5😀，分别写回6。");
    var input=input(e,"TRANSCRIPT_ERROR",true);
    var result=create(e,input);String id=(String)result.get("id");
    String payload=db.queryForObject("SELECT payload FROM feedback_snapshot WHERE feedback_id=?",String.class,id);
    var revoked=feedback.permission(user,id,new Feedback.Permission(0,false));
    assertThat(revoked.get("allowEvaluation")).isEqualTo(false);
    finish(e);
    var replay=feedback.submit(user,e.session(),e.turn(),input);
    assertThat(replay.created()).isFalse();assertThat(replay.feedback().get("allowEvaluation")).isEqualTo(false);
    assertThat(db.queryForObject("SELECT payload FROM feedback_snapshot WHERE feedback_id=?",String.class,id)).isEqualTo(payload);
    assertThat(db.queryForObject("SELECT source_hash FROM feedback_snapshot WHERE feedback_id=?",String.class,id)).isEqualTo(Support.hash(payload));
    assertThat(((JsonNode)feedback.detail(user,id).get("snapshot")).path("turn").path("transcript").asText()).isEqualTo(e.text());
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_event WHERE feedback_id=?",Integer.class,id)).isEqualTo(2);
    conflict(()->feedback.permission(user,id,new Feedback.Permission(0,true)));
    var other=new Feedback.Input(input.requestId(),input.type(),input.targetHash(),null,null,null,"改了内容",true);
    conflict(()->create(e,other));
  }

  @Test void concurrentFeedbackRetriesCreateOneSnapshotAndEvent() throws Exception {
    var e=evidence(false,true,"volatile 保证 count++ 原子");var input=input(e,"DIAGNOSIS_DISPUTE",false);
    var barrier=new CyclicBarrier(2);
    try(var executor=Executors.newFixedThreadPool(2)) {
      Callable<Feedback.Submission> call=()->{barrier.await();return feedback.submit(user,e.session(),e.turn(),input);};
      var first=executor.submit(call);var second=executor.submit(call);
      var a=first.get(10,TimeUnit.SECONDS);var b=second.get(10,TimeUnit.SECONDS);
      assertThat(a.feedback().get("id")).isEqualTo(b.feedback().get("id"));
      assertThat(List.of(a.created(),b.created())).containsExactlyInAnyOrder(true,false);
    }
    assertThat(db.queryForObject("SELECT COUNT(*) FROM training_feedback WHERE session_id=?",Integer.class,e.session())).isEqualTo(1);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_event WHERE actor_id=?",Integer.class,user)).isEqualTo(1);
  }

  @Test void transcriptFeedbackCanRaceDiagnosisWithoutLosingEvidence() throws Exception {
    var e=evidence(true,false,"volatile 保证原子");var in=input(e,"TRANSCRIPT_ERROR",false);
    var claimed=worker.claim(e.job());var barrier=new CyclicBarrier(2);
    try(var executor=Executors.newFixedThreadPool(2)) {
      var submit=executor.submit(()->{barrier.await();return feedback.submit(user,e.session(),e.turn(),in);});
      var complete=executor.submit(()->{barrier.await();return worker.complete(claimed,new Providers.Diagnosis(List.of(new Providers.Finding("可见性与原子性","WRONG",e.text())),"mechanism","fixture","fixture","v4"),1);});
      var snapshot=(JsonNode)submit.get(10,TimeUnit.SECONDS).feedback().get("snapshot");
      assertThat(complete.get(10,TimeUnit.SECONDS)).isTrue();
      assertThat(snapshot.path("turn").path("transcript").asText()).isEqualTo(e.text());
      assertThat(snapshot.path("turn").path("diagnosis").isNull()).isEqualTo(snapshot.path("actualNext").isNull());
    }
    assertThat(target(e,"TRANSCRIPT_ERROR")).isEqualTo(in.targetHash());
    assertThat(db.queryForObject("SELECT COUNT(*) FROM training_turn WHERE session_id=?",Integer.class,e.session())).isEqualTo(2);
  }

  @Test void changedTargetsConflictButIdempotentReplayKeepsOriginalSnapshot() {
    var e=evidence(true,true,"线程😀原话");var in=input(e,"TRANSCRIPT_ERROR",false);
    var created=create(e,in);
    db.update("UPDATE training_turn SET transcript=? WHERE id=?","故障注入：目标内容变化",e.turn());
    conflict(()->create(e,new Feedback.Input(Support.id(),in.type(),in.targetHash(),null,null,null,"新反馈",false)));
    assertThat(feedback.submit(user,e.session(),e.turn(),in).feedback().get("id")).isEqualTo(created.get("id"));
    assertThat(((JsonNode)feedback.detail(user,(String)created.get("id")).get("snapshot")).path("turn").path("transcript").asText()).isEqualTo(e.text());
  }

  @Test void utf16QuotesAndFeedbackEligibilityAreValidated() {
    var e=evidence(true,false,"原话😀县程");String hash=target(e,"TRANSCRIPT_ERROR");
    var good=new Feedback.Input(Support.id(),"TRANSCRIPT_ERROR",hash,new Feedback.Span(4,6,"县程"),null,"线程",null,false);
    assertThat(create(e,good).get("span")).isEqualTo(Map.of("start",4,"end",6,"quote","县程"));
    for(var bad:List.of(new Feedback.Span(2,3,e.text().substring(2,3)),new Feedback.Span(4,6,"线程"),new Feedback.Span(-1,6,"县程"))) {
      assertThatThrownBy(()->create(e,new Feedback.Input(Support.id(),"TRANSCRIPT_ERROR",hash,bad,null,null,null,false))).isInstanceOf(ResponseStatusException.class);
    }
    assertThatThrownBy(()->create(e,new Feedback.Input(Support.id(),"DIAGNOSIS_DISPUTE",hash,null,null,null,"尚无诊断",false))).isInstanceOf(ResponseStatusException.class);
    var text=evidence(false,true,"文字回答");
    assertThatThrownBy(()->create(text,new Feedback.Input(Support.id(),"TRANSCRIPT_ERROR",hash,null,null,null,"文字不能报转写错",false))).isInstanceOf(ResponseStatusException.class);
  }

  @Test void repeatedFollowupSnapshotPinsActualNextAndFeedbackDoesNotCallModels() {
    var e=evidence(false,true,"volatile 保证原子");var in=input(e,"REPEATED_FOLLOWUP",false);
    int calls=db.queryForObject("SELECT COUNT(*) FROM provider_call",Integer.class);
    int outboxes=db.queryForObject("SELECT COUNT(*) FROM outbox WHERE job_id=?",Integer.class,e.job());
    var snapshot=(JsonNode)create(e,in).get("snapshot");
    assertThat(snapshot.path("actualNext").path("prompt_id").asText()).isEqualTo("mechanism");
    assertThat(snapshot.path("turn").path("routing_decision").path("version").asText()).isEqualTo("followup-v2");
    assertThat(db.queryForObject("SELECT COUNT(*) FROM provider_call",Integer.class)).isEqualTo(calls);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox WHERE job_id=?",Integer.class,e.job())).isEqualTo(outboxes);
    assertThat(db.queryForObject("SELECT state FROM job WHERE id=?",String.class,e.job())).isEqualTo("COMPLETED");
  }

  @Test void feedbackWritesRollbackTogetherAndOwnershipNeverLeaks() {
    var e=evidence(false,true,"volatile 保证原子");var in=input(e,"DIAGNOSIS_DISPUTE",false);
    tx.executeWithoutResult(status->{create(e,in);status.setRollbackOnly();});
    assertThat(db.queryForObject("SELECT COUNT(*) FROM training_feedback WHERE user_id=?",Integer.class,user)).isZero();
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_event WHERE actor_id=?",Integer.class,user)).isZero();
    var record=create(e,in);String id=(String)record.get("id");
    for(Runnable action:List.<Runnable>of(()->feedback.detail("another-user",id),()->feedback.permission("another-user",id,new Feedback.Permission(0,true)),()->feedback.list("another-user",e.session(),null,null,20),()->feedback.submit("another-user",e.session(),e.turn(),in))) {
      assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,err->assertThat(err.getStatusCode().value()).isEqualTo(404));
    }
    assertThat(db.queryForObject("SELECT COUNT(*) FROM feedback_snapshot s JOIN training_feedback f ON f.id=s.feedback_id WHERE f.user_id=?",Integer.class,user)).isEqualTo(1);
  }

  @Test void feedbackPaginationIsStableAndScopedToCurrentUser() {
    var e=evidence(false,true,"原话");
    for(int i=0;i<5;i++)create(e,input(e,"DIAGNOSIS_DISPUTE",false));
    db.update("UPDATE training_feedback SET created_at=12345 WHERE user_id=?",user);
    Set<String> seen=new HashSet<>();String cursor=null;
    do {
      var page=feedback.list(user,e.session(),e.turn(),cursor,2);
      @SuppressWarnings("unchecked") var items=(List<Map<String,Object>>)page.get("items");
      for(var item:items)assertThat(seen.add((String)item.get("id"))).isTrue();
      cursor=(String)page.get("nextCursor");
    }while(cursor!=null);
    assertThat(seen).hasSize(5);
    assertThat(feedback.list("another-user",null,null,null,20).get("items")).asList().isEmpty();
    assertThatThrownBy(()->feedback.list(user,null,null,"invalid-cursor",20)).isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(()->feedback.list(user,null,null,null,51)).isInstanceOf(ResponseStatusException.class);
  }

  @Test void feedbackHttpUsesCreatedReplayValidationAndAuthorizationStatuses() throws Exception {
    var e=evidence(false,true,"原话");var in=input(e,"DIAGNOSIS_DISPUTE",false);
    String username=db.queryForObject("SELECT username FROM app_user WHERE id=?",String.class,user);
    String token="Bearer "+auth.login(username,"training-password").get("token");
    var mvc=MockMvcBuilders.webAppContextSetup(context).build();
    String path="/api/sessions/"+e.session()+"/turns/"+e.turn()+"/feedback";
    var response=mvc.perform(post(path).header("Authorization",token).contentType(MediaType.APPLICATION_JSON).content(Support.json(in))).andExpect(status().isCreated()).andReturn();
    String id=Support.read(response.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8),JsonNode.class).path("id").asText();
    mvc.perform(post(path).header("Authorization",token).contentType(MediaType.APPLICATION_JSON).content(Support.json(in))).andExpect(status().isOk());
    mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(Support.json(in))).andExpect(status().isUnauthorized());
    mvc.perform(patch("/api/feedback/"+id+"/evaluation-permission").header("Authorization",token).contentType(MediaType.APPLICATION_JSON).content("{\"version\":0,\"allowEvaluation\":true}")).andExpect(status().isOk());
    mvc.perform(patch("/api/feedback/"+id+"/evaluation-permission").header("Authorization",token).contentType(MediaType.APPLICATION_JSON).content("{\"version\":0,\"allowEvaluation\":false}")).andExpect(status().isConflict());
    mvc.perform(get("/api/feedback").header("Authorization",token).param("sessionId",e.session())).andExpect(status().isOk());
    mvc.perform(get("/api/feedback").header("Authorization",token).param("limit","oops")).andExpect(status().isBadRequest());
    mvc.perform(post(path).header("Authorization",token).contentType(MediaType.APPLICATION_JSON).content("{not-json")).andExpect(status().isBadRequest());
  }

  @Test void migrationFromV4PreservesExistingAnswersAndSessionVersions() throws Exception {
    String suffix=Support.id().replace("-","");
    String url="jdbc:h2:mem:upgrade_"+suffix+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    String username="sa",password="";
    try(var connection=db.getDataSource().getConnection()) {
      if(connection.getMetaData().getURL().startsWith("jdbc:mysql:")) {
        var mysql=MySqlTrainingTest.MYSQL;String schema="feedback_upgrade_"+suffix;
        var admin=new org.springframework.jdbc.datasource.DriverManagerDataSource(mysql.getJdbcUrl(),"root",mysql.getPassword());
        new org.springframework.jdbc.core.JdbcTemplate(admin).execute("CREATE DATABASE "+schema);
        url=mysql.getJdbcUrl().replace("/"+mysql.getDatabaseName(),"/"+schema);
        username="root";password=mysql.getPassword();
      }
    }
    var source=new org.springframework.jdbc.datasource.DriverManagerDataSource(url,username,password);
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").target("4").load().migrate();
    var historical=new org.springframework.jdbc.core.JdbcTemplate(source);
    historical.update("INSERT INTO app_user(id,username,password_hash) VALUES('old-user','old_user','fixture')");
    historical.update("INSERT INTO training_session(id,user_id,question_id,status,current_turn,version,created_at) VALUES('old-session','old-user','volatile-v1','COMPLETED','old-turn',13,1)");
    historical.update("INSERT INTO training_turn(id,session_id,turn_number,kind,prompt_id,prompt_text,reference_text,transcript,created_at) VALUES('old-turn','old-session',1,'MAIN','main','旧问题','旧参考',?,1)","旧回答😀原话不改");
    org.flywaydb.core.Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    assertThat(historical.queryForObject("SELECT version FROM training_session WHERE id='old-session'",Long.class)).isEqualTo(13L);
    assertThat(historical.queryForObject("SELECT transcript FROM training_turn WHERE id='old-turn'",String.class)).isEqualTo("旧回答😀原话不改");
    assertThat(historical.queryForObject("SELECT COUNT(*) FROM training_feedback",Integer.class)).isZero();
  }
}
