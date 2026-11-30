package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.net.URI;
import java.net.http.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 显式启用的真实本机 MinIO 存储集成测试，覆盖私有录音及存储生命周期。
 * 需要 MINIO_INTEGRATION 和独立测试端点，不使用 S3 模拟器；跳过不算通过。
 */
@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:minio;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "blind.worker-enabled=false", "blind.storage=minio", "blind.minio-bucket=blindtalk-storage-test"})
@ActiveProfiles("demo")
@EnabledIfEnvironmentVariable(named="MINIO_INTEGRATION",matches="true")
class MinioStorageTest {
  @Autowired AudioStorage storage;
  @Autowired JdbcTemplate db;
  @Autowired Training training;
  @Autowired Auth auth;
  @Autowired TransactionTemplate tx;
  @Autowired Environment env;
  @TempDir Path directory;
  String user;
  final MockMultipartFile file=new MockMultipartFile("file","answer.wav","audio/wav",new byte[]{1,2,3});
  @BeforeEach void account(){user=auth.register("minio_"+Support.id().replace("-", "").substring(0,12),"storage-test-password").get("userId");}
  AudioStorage store(String backend,String url){return new AudioStorage(db,tx,training,backend,directory.toString(),url,
      env.getRequiredProperty("blind.minio-user"),env.getRequiredProperty("blind.minio-password"),
      env.getRequiredProperty("blind.minio-bucket"),"ffmpeg");}

  @Test void privateObjectIsReplayableAndOwned() throws Exception {
    String request=Support.id(),id=storage.upload(user,file,request).get("id");
    assertThat(storage.upload(user,file,request).get("id")).isEqualTo(id);
    try(var in=storage.open(user,id)){assertThat(in.readAllBytes()).containsExactly(1,2,3);}
    var row=training.owned("audio_file",id,user);
    var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(env.getRequiredProperty("blind.minio-url")+"/"+row.get("bucket_name")+"/"+row.get("object_key"))).GET().build(),HttpResponse.BodyHandlers.discarding());
    assertThat(response.statusCode()).isEqualTo(403);
    assertThatThrownBy(()->storage.open("another-user",id)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    assertThatThrownBy(()->storage.upload(user,new MockMultipartFile("file","answer.wav","audio/wav",new byte[]{9}),request)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
  }

  @Test void switchingBackendStillReadsBothKindsOfRecording() throws Exception {
    AudioStorage local=store("local",env.getRequiredProperty("blind.minio-url"));
    AudioStorage minio=store("minio",env.getRequiredProperty("blind.minio-url"));
    String old=local.upload(user,file).get("id"),current=minio.upload(user,file).get("id");
    try(var in=minio.open(user,old)){assertThat(in.readAllBytes()).containsExactly(1,2,3);}
    try(var in=local.open(user,current)){assertThat(in.readAllBytes()).containsExactly(1,2,3);}
  }

  @Test void interruptedUploadAndFailedDeletionCanResume() throws Exception {
    AudioStorage unavailable=store("minio","http://127.0.0.1:1");
    String request=Support.id();
    assertThatThrownBy(()->unavailable.upload(user,file,request)).isInstanceOf(Exception.class);
    assertThat(db.queryForObject("SELECT upload_state FROM audio_file WHERE user_id=? AND upload_request=?",String.class,user,request)).isEqualTo("PENDING");
    String id=storage.upload(user,file,request).get("id");
    db.update("UPDATE audio_file SET created_at=0 WHERE id=?",id);
    unavailable.cleanup();
    assertThat(db.queryForObject("SELECT upload_state FROM audio_file WHERE id=?",String.class,id)).isEqualTo("CLEANING");
    storage.cleanup();
    assertThat(db.queryForObject("SELECT upload_state FROM audio_file WHERE id=?",String.class,id)).isEqualTo("DELETED");
  }
}
